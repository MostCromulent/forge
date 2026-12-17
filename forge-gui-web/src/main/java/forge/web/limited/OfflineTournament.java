package forge.web.limited;

import forge.LobbyPlayer;
import forge.deck.Deck;
import forge.deck.DeckGroup;
import forge.deck.DeckSection;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.gui.GuiBase;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.tournament.Tournament;
import forge.gamemodes.tournament.Tournament.Decided;
import forge.gamemodes.tournament.Tournament.MatchShape;
import forge.gamemodes.tournament.Tournament.Settings;
import forge.gamemodes.tournament.TournamentSaves;
import forge.gamemodes.tournament.TournamentSaves.Listed;
import forge.gamemodes.tournament.TournamentSaves.SaveFile;
import forge.gamemodes.tournament.TournamentSimulation;
import forge.gamemodes.tournament.TournamentView;
import forge.gamemodes.tournament.TournamentView.Standing;
import forge.gamemodes.tournament.system.TournamentPairing;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.util.IHasForgeLog;
import forge.util.Localizer;
import forge.web.WebGuiBase;
import forge.web.WebSession;
import forge.web.WebSession.Event;
import forge.web.WebSession.Setup;
import forge.web.WebSession.Stage;
import forge.web.WebSession.Tourney;
import forge.web.lobby.Lobby;
import forge.web.protocol.BrowserChannel;
import forge.web.protocol.Commands;
import forge.web.protocol.FromBrowser.MatchAction;
import forge.web.protocol.FromBrowser.Plain;
import forge.web.protocol.FromBrowser.TourneyDelete;
import forge.web.protocol.FromBrowser.TourneyLoad;
import forge.web.protocol.FromBrowser.TourneyMatch;
import forge.web.protocol.FromBrowser.TourneyRename;
import forge.web.protocol.FromBrowser.TourneyStart;
import forge.web.protocol.ToBrowser.ShapeRule;
import forge.web.protocol.ToBrowser.StructureRule;
import forge.web.protocol.ToBrowser.TourneyRules;
import forge.web.protocol.ToBrowser.TourneySave;
import forge.web.protocol.ToBrowser.TourneySaves;
import forge.web.protocol.ToBrowser.TourneyState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * One session's tournament against AI decks: a saved pool's, or the AI seats' at a table. A single queue thread runs the matches
 * one at a time: the player's own once they are ready, which OfflineLimited hosts like any pool match, and the AI matches the
 * player asks for, simulated or watched. Nothing runs until the player asks.
 */
public final class OfflineTournament implements IHasForgeLog {
    /** More entrants than any table or pool brings, for the rules the browser is sent. */
    private static final int MOST_ENTRANTS = 16;

    private final WebSession session;
    private final WebGuiBase ui;
    private final OfflineLimited limited;
    private final Lobby lobby;
    private final ExecutorService queue = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Tournament queue");
        t.setDaemon(true);
        return t;
    });
    private volatile Tournament tournament;
    private volatile Place place;
    /** The file the tournament saves to after each result. */
    private volatile String saveId;
    /** The match open on the player's screen, their own or one they watch, from its start until they leave it. */
    private volatile TournamentPairing hosting;
    private volatile boolean watching;
    /** Guards simulating, simulated and stopForPlayer, so a stop reaches the match it was meant for and no other. */
    private final Object simLock = new Object();
    /** The queue thread while it simulates a match, so that the match can be stopped. */
    private Thread simulating;
    private TournamentPairing simulated;
    /** Whether the simulation being stopped gives way to the player's match. */
    private boolean stopForPlayer;

    /**
     * Where a tournament is played from. back is the page its matches return to: a pool's, or the Tourney page of a table's. pool
     * is null for a table, whose matches are Constructed with the format's variants. deckKey finds a table's deck after the player edits it.
     */
    private record Place(Stage back, Event pool, GameType type, Set<GameType> variants, String deckKey) {
        /** The table's variants, with Two-Headed Giant when the tournament's matches are played under it. */
        Set<GameType> variants(final Tournament t) {
            if (t.settings().shape() != MatchShape.TWO_HEADED_GIANT) {
                return variants;
            }
            final Set<GameType> all = new HashSet<>(variants);
            all.add(GameType.TwoHeadedGiant);
            return all;
        }

        RegisteredPlayer register(final Tournament t, final int seat) {
            final Deck deck = t.deck(seat);
            final Set<GameType> all = variants(t);
            return all.isEmpty() ? new RegisteredPlayer(deck)
                    : RegisteredPlayer.forVariants(2 * t.settings().shape().teamSize(), all, deck, null, false, null, deck.get(DeckSection.Avatar));
        }
    }

    /** Game wins per player, added up per side. sides gives each player's side. */
    private static int[] bySide(final int[] games, final List<Integer> sides) {
        final int[] won = new int[2];
        for (int i = 0; i < games.length; i++) {
            won[sides.get(i)] += games[i];
        }
        return won;
    }

    OfflineTournament(final WebSession session, final WebGuiBase ui, final OfflineLimited limited, final Lobby lobby) {
        this.session = session;
        this.ui = ui;
        this.limited = limited;
        this.lobby = lobby;
    }

    public static final Commands<OfflineTournament> COMMANDS = new Commands<OfflineTournament>()
            .on(TourneyStart.class, OfflineTournament::start)
            .on(Plain.tourneyReady, (o, ch, c) -> o.ready(ch))
            .on(Plain.tourneySimulateAll, (o, ch, c) -> {
                final Tournament t = o.tournament;
                if (t != null) {
                    t.queueRound();
                    o.send();
                    o.queue.execute(o::step);
                }
            })
            .on(TourneyMatch.class, OfflineTournament::matchAction)
            .on(Plain.tourneyWeighted, (o, ch, c) -> o.queue.execute(() -> {
                final Tournament t = o.tournament;
                if (t != null) {
                    t.finishWeighted();
                    o.save();
                    o.send();
                }
            }))
            .on(Plain.tourneyEnd, (o, ch, c) -> o.end())
            .on(Plain.tourneySaves, (o, ch, c) -> ch.send(new TourneySaves(saves())))
            .on(TourneyLoad.class, (o, ch, c) -> o.ui.invokeInEdtLater(() -> o.load(ch, c.id())))
            .on(TourneyRename.class, (o, ch, c) -> o.queue.execute(() -> o.rename(ch, c.id(), c.name().trim())))
            .on(TourneyDelete.class, (o, ch, c) -> o.queue.execute(() -> {
                if (!c.id().equals(o.saveId)) {
                    TournamentSaves.delete(c.id());
                }
                ch.send(new TourneySaves(saves()));
            }));

    /** Renames a save. The open tournament is renamed in place, because its next save would bring the old name back. Runs on the queue. */
    private void rename(final BrowserChannel channel, final String id, final String name) {
        final Tournament t = tournament;
        if (!name.isEmpty()) {
            if (t != null && id.equals(saveId)) {
                t.rename(name);
                save();
            } else {
                final SaveFile file = TournamentSaves.read(id);
                if (file != null) {
                    TournamentSaves.write(id, file.named(name));
                }
            }
        }
        channel.send(new TourneySaves(saves()));
    }

    private void start(final BrowserChannel channel, final TourneyStart start) {
        if (!session.hosting() || hosting != null || start.structure() == null || start.ai() == null || start.between() == null) {
            return;
        }
        // A pool's tournament is one against one: its decks are built for that
        final Settings settings = new Settings(start.structure(), Math.max(0, start.rounds()), start.games() == 1 || start.games() == 5
                ? start.games() : 3, start.ai(), start.between(), start.pool() == null ? start.shape() : MatchShape.ONE_V_ONE);
        if (start.pool() == null) {
            ui.invokeInEdtLater(() -> startAtTable(channel, settings));
            return;
        }
        if (!(session.stage() instanceof Event e)) {
            return;
        }
        final DeckGroup group = e.storage().get(start.pool());
        if (group == null) {
            return;
        }
        if (group.getAiDecks().size() + 1 < settings.structure().minEntrants()) {
            channel.send(WebSession.error(Localizer.getInstance().getMessage("lblWebTourneyNeedsPlayers", settings.structure().minEntrants())));
            return;
        }
        final List<String> names = new ArrayList<>();
        final List<Deck> decks = new ArrayList<>();
        names.add(session.playerName());
        decks.add(group.getHumanDeck());
        for (int i = 0; i < group.getAiDecks().size(); i++) {
            names.add(Localizer.getInstance().getMessage("lblWebSessionOpponent", i + 1));
            decks.add(group.getAiDecks().get(i));
        }
        final Event back = new Event(e.kind(), start.pool());
        begin(new Tournament(start.pool(), settings, names, decks), new Place(back, back, back.type(), Set.of(), null), TournamentSaves.newId(), true);
    }

    /** Starts a tournament between the table's seats, then leaves the table for the tournament's page. Runs on the host UI thread. */
    private void startAtTable(final BrowserChannel channel, final Settings settings) {
        if (!(session.stage() instanceof Setup setup) || hosting != null) {
            return;
        }
        final List<String> problems = lobby.problems();
        final Lobby.Field field;
        try {
            if (!problems.isEmpty()) {
                throw new IllegalStateException(problems.get(0));
            }
            field = lobby.tournamentField(settings.shape().teamSize());
            if (field.names().size() / settings.shape().teamSize() < settings.structure().minEntrants()) {
                throw new IllegalStateException(Localizer.getInstance().getMessage(settings.shape().teamSize() > 1
                        ? "lblWebTourneyNeedsTeams" : "lblWebTourneyNeedsPlayers", settings.structure().minEntrants()));
            }
        } catch (final IllegalStateException ex) {
            channel.send(WebSession.error(ex.getMessage()));
            return;
        }
        lobby.saveLooks();
        // The tournament is named for its format, as the table's Format field shows it. Both are read before the table closes
        final String name = lobby.cardPool() != null ? lobby.cardPool().getName() : lobby.format().toString();
        final Tourney back = new Tourney(lobby.keep());
        if (!session.tableToTourney(setup, back)) {
            return;
        }
        begin(new Tournament(name, settings, field.names(), field.decks()),
                new Place(back, null, GameType.Constructed, field.variants(), field.yourKey()), TournamentSaves.newId(), false);
    }

    /** Deletes the tournaments saved for a pool, except keep, when the pool is deleted or a new tournament replaces them. */
    void forgetPool(final EventFormat kind, final String pool, final String keep) {
        for (final Listed s : TournamentSaves.list()) {
            if (kind == s.file().kind() && pool.equals(s.file().pool()) && !s.id().equals(keep)) {
                TournamentSaves.delete(s.id());
            }
        }
    }

    /** Deletes the tournaments saved for a deleted pool. */
    void forgetPool(final EventFormat kind, final String pool) {
        queue.execute(() -> forgetPool(kind, pool, saveId));
    }

    /**
     * Opens a saved tournament. A table's leaves the table for its page. A pool's opens on its pool page, which the browser opens
     * first. Runs on the host UI thread.
     */
    private void load(final BrowserChannel channel, final String id) {
        if (hosting != null) {
            return;
        }
        final SaveFile file = TournamentSaves.read(id);
        final Stage now = session.stage();
        if (file == null || (file.pool() == null ? !(now instanceof Setup)
                : !(now instanceof Event e && e.kind() == file.kind() && file.pool().equals(e.pool())))) {
            channel.send(WebSession.error(Localizer.getInstance().getMessage("lblWebTourneyLoadFailed")));
            return;
        }
        final Tournament t;
        try {
            t = Tournament.fromSaved(file.tournament());
        } catch (final RuntimeException ex) {
            netLog.error(ex, "A saved tournament could not be loaded");
            channel.send(WebSession.error(Localizer.getInstance().getMessage("lblWebTourneyLoadFailed")));
            return;
        }
        if (now instanceof Event e) {
            final Event back = new Event(e.kind(), e.pool());
            begin(t, new Place(back, back, back.type(), Set.of(), null), id, false);
            return;
        }
        final Tourney back = new Tourney(lobby.keep());
        if (!session.tableToTourney((Setup) now, back)) {
            return;
        }
        begin(t, new Place(back, null, GameType.Constructed, Set.copyOf(file.variants()), file.deckKey()), id, false);
    }

    /**
     * Opens a tournament in place of the open one, which stays saved. id names the file it saves to. replacing deletes the
     * tournaments saved before for its pool, because a pool keeps one.
     */
    private void begin(final Tournament t, final Place where, final String id, final boolean replacing) {
        queue.execute(() -> {
            if (replacing) {
                forgetPool(where.pool().kind(), where.pool().pool(), id);
            }
            tournament = t;
            place = where;
            saveId = id;
            save();
            send();
            step();
        });
    }

    /** Readies the player for their match. A deck they edited since the last round is taken first, if Between rounds allows the change. */
    private void ready(final BrowserChannel channel) {
        final Tournament t = tournament;
        final Place where = place;
        if (t == null || where == null || hosting != null) {
            return;
        }
        if (t.settings().between() != Tournament.BetweenRounds.LOCKED) {
            final Deck now = where.pool() != null ? poolDeck(where.pool()) : lobby.catalog().deck(where.deckKey());
            if (now != null && !t.changeDeck(now)) {
                channel.send(WebSession.error(Localizer.getInstance().getMessage("lblWebTourneyDeckChangeRefused")));
                return;
            }
        }
        // The player's match does not wait for a simulation: it stops, and that match goes back to waiting
        synchronized (simLock) {
            t.setHumanReady(true);
            if (simulating != null) {
                stopForPlayer = true;
                simulating.interrupt();
            }
        }
        send();
        queue.execute(() -> {
            save();
            step();
        });
    }

    private static Deck poolDeck(final Event pool) {
        final DeckGroup group = pool.storage().get(pool.pool());
        return group == null ? null : group.getHumanDeck();
    }

    /** Leaves the tournament. A table's stays saved and the table is set up again. A pool's is ended, and its save deleted. */
    private void end() {
        queue.execute(() -> {
            final Place where = place;
            if (hosting != null || where == null) {
                return;
            }
            if (where.pool() != null && saveId != null) {
                TournamentSaves.delete(saveId);
                session.tell(new TourneySaves(saves()));
            }
            tournament = null;
            place = null;
            saveId = null;
            send();
            if (where.back() instanceof Tourney table) {
                ui.invokeInEdtLater(() -> session.tourneyToTable(table));
            }
        });
    }

    /** Simulates or watches one AI match, or stops it: a running simulation ends, and a queued match leaves the line. */
    private void matchAction(final BrowserChannel channel, final TourneyMatch command) {
        final Tournament t = tournament;
        final TournamentPairing pairing = t == null || command.action() == null ? null : t.pairing(command.round(), command.match());
        if (pairing == null || Tournament.hasHuman(pairing)) {
            return;
        }
        switch (command.action()) {
            case SIMULATE, WATCH -> {
                t.queue(pairing, command.action() == MatchAction.WATCH);
                queue.execute(this::step);
            }
            case STOP -> {
                synchronized (simLock) {
                    if (simulated == pairing) {
                        stopForPlayer = false;
                        simulating.interrupt();
                    } else {
                        t.unqueue(pairing);
                    }
                }
            }
        }
        send();
    }

    /** Runs the next match, if one can run. Runs on the queue thread, and queues itself again after each AI match. */
    private void step() {
        final Tournament t = tournament;
        if (t == null || hosting != null) {
            return;
        }
        final TournamentPairing next = t.next();
        if (next == null) {
            send();
            return;
        }
        if (Tournament.hasHuman(next) || t.watched(next)) {
            hostMatch(t, next);
            return;
        }
        synchronized (simLock) {
            // A Ready or a Stop that came after next() chose this match changes what runs
            if (t.next() != next) {
                queue.execute(this::step);
                return;
            }
            simulating = Thread.currentThread();
            simulated = next;
        }
        simulate(t, next);
        save();
        send();
        queue.execute(this::step);
    }

    private void simulate(final Tournament t, final TournamentPairing pairing) {
        final List<Integer> who = Tournament.entrants(pairing);
        final List<RegisteredPlayer> players = new ArrayList<>();
        final List<Integer> sides = new ArrayList<>();
        final Place where = place;
        for (int side = 0; side < who.size(); side++) {
            for (final int seat : t.seats(who.get(side))) {
                players.add(where.register(t, seat).setPlayer(GamePlayerUtil.createAiPlayer(t.seatName(seat), 0, 0)));
                players.get(players.size() - 1).setTeamNumber(side);
                sides.add(side);
            }
        }
        final GameRules rules = new GameRules(where.type());
        rules.setGamesPerMatch(t.settings().games());
        rules.setAppliedVariants(where.variants(t));
        t.live(pairing, 1, new int[2], true);
        send();
        int[] games;
        try {
            games = bySide(TournamentSimulation.play(rules, players, (game, score) -> {
                t.live(pairing, game + 1, bySide(score, sides), true);
                send();
            }, turn -> {
                t.progress(pairing, turn);
                send();
            }), sides);
        } catch (final InterruptedException ex) {
            synchronized (simLock) {
                t.stop(pairing, stopForPlayer);
            }
            return;
        } catch (final RuntimeException ex) {
            netLog.error(ex, "A simulated tournament match failed; it gets a weighted result");
            games = null;
        } finally {
            synchronized (simLock) {
                simulating = null;
                simulated = null;
                // A stop that came as the match ended leaves the result standing
                Thread.interrupted();
            }
        }
        if (games == null || games[0] == games[1]) {
            final int[] weighted = t.weighted(pairing);
            t.report(pairing, weighted[0] > weighted[1] ? 0 : 1, weighted, Decided.WEIGHTED);
        } else {
            t.report(pairing, games[0] > games[1] ? 0 : 1, games, Decided.SIMULATED);
        }
    }

    /**
     * Opens a match on the player's screen, on the host UI thread: the player's own, or an AI match they watch from its first
     * seat, which the AI plays. If it cannot start, the player is no longer ready and the queue moves on.
     */
    private void hostMatch(final Tournament t, final TournamentPairing pairing) {
        final boolean watch = !Tournament.hasHuman(pairing);
        final List<Integer> who = Tournament.entrants(pairing);
        // The screen's own seat is the first of its side: the player's, or the watched match's first entrant's
        final int side = watch || who.get(0) == 0 ? 0 : 1;
        final int mine = who.get(side);
        final int other = who.get(1 - side);
        final Place where = place;
        final Deck own = t.deck(t.seats(mine).get(0));
        final GameType limitedType = where.pool() == null ? null : OfflineLimited.poolType(where.type(), own);
        final Set<GameType> variants = where.variants(t);
        final Runnable start = where.pool() != null ? () -> FModel.getLimitedMatch().startMatch(where.type(), own, List.of(t.deck(other))) : () -> {
            final List<RegisteredPlayer> players = new ArrayList<>();
            for (final int entrant : List.of(mine, other)) {
                for (final int seat : t.seats(entrant)) {
                    final RegisteredPlayer p = where.register(t, seat)
                            .setPlayer(players.isEmpty() ? GamePlayerUtil.getGuiPlayer() : GamePlayerUtil.createAiPlayer(t.seatName(seat), 0, 0));
                    p.setTeamNumber(entrant == mine ? 0 : 1);
                    players.add(p);
                }
            }
            GuiBase.getInterface().hostMatch().startMatch(GameType.Constructed, variants.isEmpty() ? null : variants,
                    players, players.get(0), GuiBase.getInterface().getNewGuiGame());
        };
        hosting = pairing;
        watching = watch;
        t.live(pairing, 1, new int[2], false);
        send();
        ui.invokeInEdtLater(() -> {
            final List<String> names = where.pool() != null ? List.of(t.entrantName(other))
                    : Stream.concat(t.seats(mine).stream().skip(1), t.seats(other).stream()).map(t::seatName).collect(Collectors.toList());
            final String watchAs = !watch ? null : where.pool() != null ? t.entrantName(mine) : t.seatName(t.seats(mine).get(0));
            final boolean started = limited.playTournamentMatch(where.back(), limitedType, start, names, watchAs, t.settings().games(),
                    (match, me) -> queue.execute(() -> afterGame(t, pairing, match, me, side)));
            if (!started) {
                queue.execute(() -> {
                    hosting = null;
                    if (watch) {
                        t.stop(pairing, false);
                    } else {
                        t.live(null, 0, new int[2], false);
                        t.setHumanReady(false);
                    }
                    send();
                    step();
                });
            }
        });
    }

    /** After each game of the match on screen: the live score, then the result once the match is over. side is the screen's side. */
    private void afterGame(final Tournament t, final TournamentPairing pairing, final Match match, final LobbyPlayer me, final int side) {
        if (t != tournament || t.live() != pairing) {
            return;
        }
        final int[] score = score(match, me, side);
        if (match.isMatchOver()) {
            t.report(pairing, score[side] > score[1 - side] ? side : 1 - side, score, watching ? Decided.SIMULATED : Decided.PLAYED);
            save();
        } else {
            t.live(pairing, match.getOutcomes().size() + 1, score, false);
        }
        send();
    }

    /**
     * The player left the match on screen. Their own, if not yet over, is lost, keeping the games played. A watched one goes
     * back to waiting. Then the queue moves on.
     */
    public void leftMatch(final Match match, final LobbyPlayer me) {
        queue.execute(() -> {
            final Tournament t = tournament;
            final TournamentPairing pairing = hosting;
            hosting = null;
            if (t == null || pairing == null) {
                return;
            }
            if (t.live() == pairing && watching) {
                t.stop(pairing, false);
            } else if (t.live() == pairing) {
                final int side = Tournament.entrants(pairing).get(0) == 0 ? 0 : 1;
                final int[] score = match == null ? new int[2] : score(match, me, side);
                t.report(pairing, 1 - side, score, Decided.FORFEIT);
                save();
            }
            send();
            step();
        });
    }

    /**
     * Game wins in the pairing's order of players. side is the screen's side. A watched match's seat was handed to the AI, which
     * plays it as a new player of the same name, so the seat is found by name.
     */
    private static int[] score(final Match match, final LobbyPlayer me, final int side) {
        final LobbyPlayer seat = match.getPlayers().stream().map(RegisteredPlayer::getPlayer).filter(p -> p.getName().equals(me.getName()))
                .findFirst().orElse(me);
        final int mine = match.getGamesWonBy(seat);
        final int theirs = (int) match.getOutcomes().stream().filter(o -> !o.isDraw()).count() - mine;
        return side == 0 ? new int[] {mine, theirs} : new int[] {theirs, mine};
    }

    /** Saves the tournament with its results so far. Runs on the queue, so saves cannot overtake one another. */
    private void save() {
        final Tournament t = tournament;
        final Place where = place;
        final String id = saveId;
        if (t == null || where == null || id == null) {
            return;
        }
        final Event pool = where.pool();
        TournamentSaves.write(id, new SaveFile(t.save(), pool == null ? null : pool.kind(), pool == null ? null : pool.pool(),
                List.copyOf(where.variants()), where.deckKey()));
    }

    /** The saved tournaments as the browser lists them, running ones first, then the most recently saved. Each is replayed for its progress. */
    private static List<TourneySave> saves() {
        final List<TourneySave> out = new ArrayList<>();
        for (final Listed s : TournamentSaves.list()) {
            final TournamentView v;
            try {
                v = Tournament.fromSaved(s.file().tournament()).view();
            } catch (final RuntimeException ex) {
                netLog.warn(ex, "Saved tournament {} could not be replayed", s.id());
                continue;
            }
            final Standing mine = v.standings().stream().filter(x -> x.entrant() == 0).findFirst().orElse(null);
            final int finished = !v.over() ? 0 : v.champion() == 0 ? 1 : v.standings().indexOf(mine) + 1;
            out.add(new TourneySave(s.id(), s.file().kind(), s.file().pool(), v.name(), v.settings().structure(), v.round(), v.rounds(),
                    v.over(), mine == null ? 0 : mine.wins() + mine.byes(), mine == null ? 0 : mine.losses(), finished, s.file().saved()));
        }
        out.sort(Comparator.comparing(TourneySave::over).thenComparing(TourneySave::saved, Comparator.reverseOrder()));
        return out;
    }

    /** What the browser checks a setup by: each structure's least field and its rounds for each field size, and each shape's team size. */
    public static TourneyRules rules() {
        final List<StructureRule> structures = new ArrayList<>();
        for (final Tournament.Structure s : Tournament.Structure.values()) {
            final List<Integer> rounds = new ArrayList<>();
            for (int n = 0; n <= MOST_ENTRANTS; n++) {
                rounds.add(n < 2 ? 0 : Tournament.defaultRounds(s, n));
            }
            structures.add(new StructureRule(s, s.minEntrants(), rounds));
        }
        final List<ShapeRule> shapes = new ArrayList<>();
        for (final MatchShape m : MatchShape.values()) {
            shapes.add(new ShapeRule(m, m.teamSize()));
        }
        return new TourneyRules(structures, shapes);
    }

    public TourneyState state() {
        final Tournament t = tournament;
        final Place p = place;
        if (t == null || p == null) {
            return new TourneyState(null, null, null, null, false, false, 0);
        }
        return new TourneyState(p.pool() == null ? null : p.pool().kind(), p.pool() == null ? null : p.pool().pool(), p.deckKey(), t.view(),
                hosting != null, hosting != null && watching, session.avatarIndex());
    }

    public void send() {
        session.tell(state());
    }

    /** Sends the tournament and the saved ones, which a pool's card shows. */
    public void resend(final BrowserChannel channel) {
        channel.send(state());
        channel.send(new TourneySaves(saves()));
    }
}

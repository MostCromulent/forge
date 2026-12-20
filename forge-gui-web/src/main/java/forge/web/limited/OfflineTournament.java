package forge.web.limited;

import forge.LobbyPlayer;
import forge.deck.Deck;
import forge.deck.DeckGroup;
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
import forge.gamemodes.tournament.TournamentDecks;
import forge.gamemodes.tournament.TournamentQueue;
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
import forge.web.protocol.ToBrowser.ShapeChoice;
import forge.web.protocol.ToBrowser.StructureChoice;
import forge.web.protocol.ToBrowser.TourneyChoices;
import forge.web.protocol.ToBrowser.TourneySave;
import forge.web.protocol.ToBrowser.TourneySaves;
import forge.web.protocol.ToBrowser.TourneyState;

import java.util.ArrayList;
import java.util.Comparator;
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
    /** The player's entrant, and the player's seat. */
    private static final int PLAYER = 0;

    private final WebSession session;
    private final WebGuiBase ui;
    private final OfflineLimited limited;
    private final Lobby lobby;
    private final ExecutorService queue = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Tournament queue");
        t.setDaemon(true);
        return t;
    });
    private volatile TournamentQueue matches;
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
    /** The changes of tournament on the queue. No match starts until they have run. Guarded by simLock. */
    private int changes;

    /**
     * Where a tournament is played from, and its decks. back is the page its matches return to: a pool's, or the Tourney page of a
     * table's. pool is null for a table, whose matches are Constructed with the format's variants. deckKey finds a table's deck after
     * the player edits it.
     */
    private record Place(Stage back, Event pool, GameType type, Set<GameType> variants, String deckKey, TournamentDecks decks) {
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
                final TournamentQueue q = o.matches;
                if (q != null) {
                    q.queueRound();
                    o.send();
                    o.queue.execute(o::step);
                }
            })
            .on(TourneyMatch.class, OfflineTournament::matchAction)
            .on(Plain.tourneyWeighted, (o, ch, c) -> o.finishWeighted())
            .on(Plain.tourneyEnd, (o, ch, c) -> o.end())
            .on(Plain.tourneySaves, (o, ch, c) -> ch.send(new TourneySaves(saves())))
            .on(TourneyLoad.class, (o, ch, c) -> o.ui.invokeInEdtLater(() -> o.load(ch, c.id())))
            .on(TourneyRename.class, (o, ch, c) -> o.rename(ch, c.id(), c.name().trim()))
            .on(TourneyDelete.class, (o, ch, c) -> {
                if (!c.id().equals(o.saveId)) {
                    TournamentSaves.delete(c.id());
                }
                ch.send(new TourneySaves(saves()));
            });

    /**
     * Renames a save. The open tournament is renamed in place, because its next save would bring the old name back, and on the
     * queue, so that save cannot overtake another. Any other save is renamed at once, without waiting for a match on the queue.
     */
    private void rename(final BrowserChannel channel, final String id, final String name) {
        final TournamentQueue q = matches;
        if (name.isEmpty()) {
            channel.send(new TourneySaves(saves()));
        } else if (q != null && id.equals(saveId)) {
            queue.execute(() -> {
                q.tournament().rename(name);
                save();
                channel.send(new TourneySaves(saves()));
            });
        } else {
            final SaveFile file = TournamentSaves.read(id);
            if (file != null) {
                TournamentSaves.write(id, file.named(name));
            }
            channel.send(new TourneySaves(saves()));
        }
    }

    /** Decides the round's other AI matches. They leave the line at once, so that none starts while this waits for the one being played. */
    private void finishWeighted() {
        final TournamentQueue q = matches;
        final Place where = place;
        if (q == null || where == null) {
            return;
        }
        q.clear();
        queue.execute(() -> {
            if (q == matches) {
                q.finishWeighted(where.decks().strengths(q.tournament()));
                save();
                send();
            }
        });
    }

    /**
     * Runs a change of tournament on the queue, without waiting for AI matches: the one being simulated stops and goes back to waiting,
     * and steps already on the queue start no other.
     */
    private void change(final Runnable change) {
        synchronized (simLock) {
            changes++;
            if (simulating != null) {
                stopForPlayer = false;
                simulating.interrupt();
            }
        }
        queue.execute(() -> {
            synchronized (simLock) {
                changes--;
            }
            change.run();
        });
    }

    private boolean changing() {
        synchronized (simLock) {
            return changes > 0;
        }
    }

    private void start(final BrowserChannel channel, final TourneyStart start) {
        if (!session.hosting() || hosting != null || start.pool() == null || start.structure() == null || start.ai() == null || start.between() == null
                || !(session.stage() instanceof Event e)) {
            return;
        }
        // A pool's tournament is one against one: its decks are built for that
        final Settings settings = new Settings(start.structure(), start.rounds(), start.games() == 1 || start.games() == 5
                ? start.games() : 3, start.ai(), start.between(), MatchShape.ONE_V_ONE);
        final DeckGroup group = e.storage().get(start.pool());
        if (group == null) {
            return;
        }
        final String problem = settings.structure().problem(group.getAiDecks().size() + 1, false);
        if (problem != null) {
            channel.send(WebSession.error(problem));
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
        begin(new Tournament(start.pool(), settings, names, 1), new Place(back, back, back.type(), Set.of(), null, new TournamentDecks(decks)),
                TournamentSaves.newId(), true);
    }

    /** Starts the table's tournament between its seats, then leaves the table for the tournament's page. Runs on the host UI thread. */
    public void startAtTable(final BrowserChannel channel) {
        final Settings settings = lobby.tourneySettings();
        if (!(session.stage() instanceof Setup setup) || hosting != null || settings == null) {
            return;
        }
        final List<String> problems = lobby.problems();
        final Lobby.Field field = lobby.tournamentField();
        if (!problems.isEmpty() || field == null) {
            channel.send(WebSession.error(!problems.isEmpty() ? problems.get(0) : Localizer.getInstance().getMessage("lblWebSessionNoLobby")));
            return;
        }
        lobby.saveLooks();
        // The tournament is named for its format, as the table's Format field shows it. Both are read before the table closes
        final String name = lobby.cardPool() != null ? lobby.cardPool().getName() : lobby.format().toString();
        final Tourney back = new Tourney(lobby.keep());
        if (!session.tableToTourney(setup, back)) {
            return;
        }
        begin(new Tournament(name, settings, field.names(), 1),
                new Place(back, null, GameType.Constructed, field.variants(), field.yourKey(), new TournamentDecks(field.decks())), TournamentSaves.newId(), false);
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
        final TournamentDecks decks;
        try {
            t = Tournament.fromSaved(file.tournament());
            decks = TournamentDecks.fromSaved(file.decks());
        } catch (final RuntimeException ex) {
            netLog.error(ex, "A saved tournament could not be loaded");
            channel.send(WebSession.error(Localizer.getInstance().getMessage("lblWebTourneyLoadFailed")));
            return;
        }
        if (now instanceof Event e) {
            final Event back = new Event(e.kind(), e.pool());
            begin(t, new Place(back, back, back.type(), Set.of(), null, decks), id, false);
            return;
        }
        final Tourney back = new Tourney(lobby.keep());
        if (!session.tableToTourney((Setup) now, back)) {
            return;
        }
        begin(t, new Place(back, null, GameType.Constructed, Set.copyOf(file.variants()), file.deckKey(), decks), id, false);
    }

    /**
     * Opens a tournament in place of the open one, which stays saved. id names the file it saves to. replacing deletes the
     * tournaments saved before for its pool, because a pool keeps one.
     */
    private void begin(final Tournament t, final Place where, final String id, final boolean replacing) {
        change(() -> {
            if (replacing) {
                forgetPool(where.pool().kind(), where.pool().pool(), id);
            }
            matches = new TournamentQueue(t);
            place = where;
            saveId = id;
            save();
            send();
            step();
        });
    }

    /** Readies the player for their match. A deck they edited since the last round is taken first, if Between rounds allows the change. */
    private void ready(final BrowserChannel channel) {
        final TournamentQueue q = matches;
        final Place where = place;
        if (q == null || where == null || hosting != null) {
            return;
        }
        final Tournament.BetweenRounds between = q.tournament().settings().between();
        if (between != Tournament.BetweenRounds.LOCKED) {
            final Deck now = where.pool() != null ? poolDeck(where.pool()) : lobby.catalog().deck(where.deckKey());
            if (now != null && !where.decks().change(PLAYER, now, between)) {
                channel.send(WebSession.error(Localizer.getInstance().getMessage("lblWebTourneyDeckChangeRefused")));
                return;
            }
        }
        // The player's match does not wait for a simulation: it stops, and that match goes back to waiting
        synchronized (simLock) {
            q.setReady(PLAYER, true);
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
        change(() -> {
            final Place where = place;
            if (hosting != null || where == null) {
                return;
            }
            if (where.pool() != null && saveId != null) {
                TournamentSaves.delete(saveId);
                session.tell(new TourneySaves(saves()));
            }
            matches = null;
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
        final TournamentQueue q = matches;
        final TournamentPairing pairing = q == null || command.action() == null ? null : q.tournament().pairing(command.round(), command.match());
        if (pairing == null || q.tournament().hasHuman(pairing)) {
            return;
        }
        switch (command.action()) {
            case SIMULATE, WATCH -> {
                q.queue(pairing, command.action() == MatchAction.WATCH);
                queue.execute(this::step);
            }
            case STOP -> {
                synchronized (simLock) {
                    if (simulated == pairing) {
                        stopForPlayer = false;
                        simulating.interrupt();
                    } else {
                        q.unqueue(pairing);
                    }
                }
            }
        }
        send();
    }

    /** Runs the next match, if one can run. Runs on the queue thread, and queues itself again after each AI match. */
    private void step() {
        final TournamentQueue q = matches;
        if (q == null || hosting != null || changing()) {
            return;
        }
        final TournamentPairing next = q.next();
        if (next == null) {
            send();
            return;
        }
        if (q.tournament().hasHuman(next) || q.watched(next)) {
            hostMatch(q, next);
            return;
        }
        synchronized (simLock) {
            if (changing()) {
                return;
            }
            // A Ready or a Stop that came after next() chose this match changes what runs
            if (q.next() != next) {
                queue.execute(this::step);
                return;
            }
            simulating = Thread.currentThread();
            simulated = next;
        }
        simulate(q, next);
        save();
        send();
        queue.execute(this::step);
    }

    private void simulate(final TournamentQueue q, final TournamentPairing pairing) {
        final Tournament t = q.tournament();
        final Place where = place;
        final List<RegisteredPlayer> players = where.decks().players(t, Tournament.entrants(pairing), where.variants(),
                seat -> GamePlayerUtil.createAiPlayer(t.seatName(seat), 0, 0));
        final GameRules rules = new GameRules(where.type());
        rules.setGamesPerMatch(t.settings().games());
        rules.setAppliedVariants(t.variants(where.variants()));
        q.live(pairing, 1, new int[2], true);
        send();
        int[] games;
        try {
            games = TournamentSimulation.play(rules, players, (game, score) -> {
                q.live(pairing, game + 1, score, true);
                send();
            }, turn -> {
                q.progress(pairing, turn);
                send();
            });
        } catch (final InterruptedException ex) {
            synchronized (simLock) {
                q.stop(pairing, stopForPlayer);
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
        t.reportSimulated(pairing, games, where.decks().strengths(t));
    }

    /**
     * Opens a match on the player's screen, on the host UI thread: the player's own, or an AI match they watch from its first
     * seat, which the AI plays. If it cannot start, the player is no longer ready and the queue moves on.
     */
    private void hostMatch(final TournamentQueue q, final TournamentPairing pairing) {
        final Tournament t = q.tournament();
        final boolean watch = !t.hasHuman(pairing);
        final List<Integer> who = Tournament.entrants(pairing);
        // The screen's own seat is the first of its side: the player's, or the watched match's first entrant's
        final int side = watch ? 0 : who.indexOf(PLAYER);
        final int mine = who.get(side);
        final int other = who.get(1 - side);
        final Place where = place;
        final Deck own = where.decks().deck(t.seats(mine).get(0));
        final GameType limitedType = where.pool() == null ? null : OfflineLimited.poolType(where.type(), own);
        final Set<GameType> variants = t.variants(where.variants());
        final Runnable start = where.pool() != null ? () -> FModel.getLimitedMatch().startMatch(where.type(), own, List.of(where.decks().deck(other))) : () -> {
            final int screen = t.seats(mine).get(0);
            final List<RegisteredPlayer> players = where.decks().players(t, List.of(mine, other), where.variants(),
                    seat -> seat == screen ? GamePlayerUtil.getGuiPlayer() : GamePlayerUtil.createAiPlayer(t.seatName(seat), 0, 0));
            GuiBase.getInterface().hostMatch().startMatch(GameType.Constructed, variants.isEmpty() ? null : variants,
                    players, players.get(0), GuiBase.getInterface().getNewGuiGame());
        };
        hosting = pairing;
        watching = watch;
        q.live(pairing, 1, new int[2], false);
        send();
        ui.invokeInEdtLater(() -> {
            final List<String> names = where.pool() != null ? List.of(t.entrantName(other))
                    : Stream.concat(t.seats(mine).stream().skip(1), t.seats(other).stream()).map(t::seatName).collect(Collectors.toList());
            final String watchAs = !watch ? null : where.pool() != null ? t.entrantName(mine) : t.seatName(t.seats(mine).get(0));
            final boolean started = limited.playTournamentMatch(where.back(), limitedType, start, names, watchAs, t.settings().games(),
                    (match, me) -> queue.execute(() -> afterGame(q, pairing, match, me, side)));
            if (!started) {
                queue.execute(() -> {
                    hosting = null;
                    q.stop(pairing, false);
                    if (!watch) {
                        q.setReady(PLAYER, false);
                    }
                    send();
                    step();
                });
            }
        });
    }

    /** After each game of the match on screen: the live score, then the result once the match is over. side is the screen's side. */
    private void afterGame(final TournamentQueue q, final TournamentPairing pairing, final Match match, final LobbyPlayer me, final int side) {
        if (q != matches || q.live() != pairing) {
            return;
        }
        final int[] score = Tournament.score(match, seat(match, me));
        if (match.isMatchOver()) {
            q.tournament().reportSide(pairing, side, score, score[0] > score[1], watching ? Decided.SIMULATED : Decided.PLAYED);
            save();
        } else {
            q.live(pairing, match.getOutcomes().size() + 1, Tournament.inPairingOrder(side, score), false);
        }
        send();
    }

    /**
     * The player left the match on screen. Their own, if not yet over, is lost, keeping the games played. A watched one goes
     * back to waiting. Then the queue moves on.
     */
    public void leftMatch(final Match match, final LobbyPlayer me) {
        queue.execute(() -> {
            final TournamentQueue q = matches;
            final TournamentPairing pairing = hosting;
            hosting = null;
            if (q == null || pairing == null) {
                return;
            }
            if (q.live() == pairing && watching) {
                q.stop(pairing, false);
            } else if (q.live() == pairing) {
                q.tournament().reportSide(pairing, Tournament.entrants(pairing).indexOf(PLAYER),
                        match == null ? new int[2] : Tournament.score(match, seat(match, me)), false, Decided.FORFEIT);
                save();
            }
            send();
            step();
        });
    }

    /**
     * The screen's seat in the match. A watched match's seat was handed to the AI, which plays it as a new player of the same name,
     * so the seat is found by name.
     */
    private static LobbyPlayer seat(final Match match, final LobbyPlayer me) {
        return match.getPlayers().stream().map(RegisteredPlayer::getPlayer).filter(p -> p.getName().equals(me.getName())).findFirst().orElse(me);
    }

    /** Saves the tournament with its results so far. Runs on the queue, so saves cannot overtake one another. */
    private void save() {
        final TournamentQueue q = matches;
        final Place where = place;
        final String id = saveId;
        if (q == null || where == null || id == null) {
            return;
        }
        final Event pool = where.pool();
        TournamentSaves.write(id, new SaveFile(q.tournament().save(), where.decks().save(), pool == null ? null : pool.kind(), pool == null ? null : pool.pool(),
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
            final Standing mine = v.standings().stream().filter(x -> x.entrant() == PLAYER).findFirst().orElse(null);
            final int finished = !v.over() ? 0 : v.champion() == PLAYER ? 1 : v.standings().indexOf(mine) + 1;
            out.add(new TourneySave(s.id(), s.file().kind(), s.file().pool(), v.name(), v.settings().structure(), v.round(), v.rounds(),
                    v.over(), mine == null ? 0 : mine.wins(), mine == null ? 0 : mine.losses(), finished, s.file().saved()));
        }
        out.sort(Comparator.comparing(TourneySave::over).thenComparing(TourneySave::saved, Comparator.reverseOrder()));
        return out;
    }

    /** The tournaments this many seats can play with teams of the shape's size: what the browser offers and greys out. */
    public static TourneyChoices choices(final int seats, final MatchShape shape) {
        final int size = shape.teamSize();
        final int entrants = seats / size;
        final List<StructureChoice> structures = new ArrayList<>();
        for (final Tournament.Structure s : Tournament.Structure.values()) {
            structures.add(new StructureChoice(s, Tournament.defaultRounds(s, entrants), s.problem(entrants, size > 1)));
        }
        final List<ShapeChoice> shapes = new ArrayList<>();
        for (final MatchShape m : MatchShape.values()) {
            shapes.add(new ShapeChoice(m, m.problem(seats)));
        }
        return new TourneyChoices(structures, shapes, Tournament.roundChoices(Tournament.Structure.SWISS, entrants));
    }

    public TourneyState state() {
        final TournamentQueue q = matches;
        final Place p = place;
        if (q == null || p == null) {
            return new TourneyState(null, null, null, null, false, false, 0);
        }
        return new TourneyState(p.pool() == null ? null : p.pool().kind(), p.pool() == null ? null : p.pool().pool(), p.deckKey(), q.view(),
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

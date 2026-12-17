package forge.gamemodes.tournament;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.IntToDoubleFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import forge.LobbyPlayer;
import forge.ai.LobbyPlayerAi;
import forge.game.GameType;
import forge.gamemodes.tournament.TournamentView.Entrant;
import forge.gamemodes.tournament.TournamentView.LogKind;
import forge.gamemodes.tournament.TournamentView.LogLine;
import forge.gamemodes.tournament.TournamentView.Mark;
import forge.gamemodes.tournament.TournamentView.Match;
import forge.gamemodes.tournament.TournamentView.MatchState;
import forge.gamemodes.tournament.TournamentView.Standing;
import forge.gamemodes.tournament.system.AbstractTournament;
import forge.gamemodes.tournament.system.TournamentBracket;
import forge.gamemodes.tournament.system.TournamentGauntlet;
import forge.gamemodes.tournament.system.TournamentPairing;
import forge.gamemodes.tournament.system.TournamentPlayer;
import forge.gamemodes.tournament.system.TournamentRoundRobin;
import forge.gamemodes.tournament.system.TournamentSwiss;
import forge.util.Localizer;
import forge.util.MyRandom;

/**
 * A tournament over a field of entrants: its settings, its pairing engine, and how each result was decided. It holds no decks,
 * so each GUI keeps them in its own way, such as in {@link TournamentDecks}.
 * Entrant 0 is the human player; the others are played by the AI. Every instance method is synchronized, because the host's queue and
 * the threads that report results both use it.
 */
public final class Tournament {
    public enum Structure {
        SWISS, SINGLE_ELIMINATION, ROUND_ROBIN, GAUNTLET;

        /** The fewest entrants the structure can pair. Swiss with two would play the same match every round. */
        private int minEntrants() {
            return this == SWISS ? 3 : 2;
        }

        /** Why a field of this many entrants cannot play the structure, or null. teams says whether each entrant is a team. */
        public String problem(final int entrants, final boolean teams) {
            return entrants >= minEntrants() ? null
                    : Localizer.getInstance().getMessage(teams ? "lblTourneyNeedsTeams" : "lblTourneyNeedsPlayers", minEntrants());
        }
    }
    /** Who plays each match: one player against another, or one team of two against another, under Two-Headed Giant's rules or not. */
    public enum MatchShape {
        ONE_V_ONE, TWO_V_TWO, TWO_HEADED_GIANT;

        public int teamSize() {
            return this == ONE_V_ONE ? 1 : 2;
        }

        /** Why this many seats cannot be split into two or more whole teams of the shape, or null. */
        public String problem(final int seats) {
            final int size = teamSize();
            return size == 1 || seats % size == 0 && seats >= 2 * size ? null : Localizer.getInstance().getMessage("lblTourneyEvenSeats");
        }
    }
    public enum AiMatches { WEIGHTED, SIMULATED }
    public enum BetweenRounds { SIDEBOARD, FREE, LOCKED }
    public enum Decided { PLAYED, SIMULATED, WEIGHTED, BYE, FORFEIT }

    /** games is the most games in a match: 1, 3 or 5. */
    public record Settings(Structure structure, int rounds, int games, AiMatches ai, BetweenRounds between, MatchShape shape) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    /**
     * A tournament as it is kept between sessions: what it started from, and each result in the order it was reported.
     * entrants are each seat's name, a team's seats in turn. A match that was being played when it was saved is played again.
     */
    public record Saved(String name, Settings settings, long seed, List<String> entrants, List<LogLine> results) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;

        public Saved named(final String newName) {
            return new Saved(newName, settings, seed, entrants, results);
        }
    }

    /** The share of weighted results the stronger side wins, as in Quest's draft tournaments. */
    private static final int STRONGER_WINS_PERCENT = 75;
    /** A game-win or match-win share below a third counts as a third, as Magic's tiebreakers do. */
    private static final double FLOOR = 1.0 / 3;

    private String name;
    private final Settings settings;
    private final long seed;
    /** Each seat's name, a team's seats in turn. */
    private final List<String> seatNames;
    private final List<TournamentPlayer> players = new ArrayList<>();
    private final AbstractTournament engine;
    private final Map<TournamentPairing, Decided> decided = new IdentityHashMap<>();
    /** The order each pairing was made in. A round lists its matches in this order, so a bracket's boxes stay where they began. */
    private final Map<TournamentPairing, Integer> made = new IdentityHashMap<>();
    /** The AI matches the player asked to be played, in the order asked. The value is true for one to be watched. */
    private final Map<TournamentPairing, Boolean> queued = new LinkedHashMap<>();
    /** AI matches whose simulation was stopped so the player's match could start. */
    private final Set<TournamentPairing> stopped = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<LogLine> log = new ArrayList<>();
    /** Decides weighted results. It is seeded with the tournament, so the same seed gives the same results. */
    private final Random random;
    private TournamentPairing live;
    private int liveGame;
    private int[] liveScore = new int[2];
    private boolean liveSimulating;
    private int liveTurn;
    private boolean humanReady;

    /** seatNames are each seat's, a team's seats in turn, starting with the player's own seat, as GameLobby.tournamentSeats orders them. */
    public Tournament(final String name, final Settings settings, final List<String> seatNames) {
        this(name, settings, seatNames, MyRandom.getRandom().nextLong());
    }

    /** seed decides the pairings, so the same seed and the same results pair the same matches. */
    private Tournament(final String name, final Settings settings, final List<String> seatNames, final long seed) {
        final int size = settings.shape().teamSize();
        final List<Integer> teamOf = IntStream.range(0, seatNames.size()).mapToObj(i -> i / size).collect(Collectors.toList());
        final String problem = problem(settings.structure(), settings.shape(), teamOf);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        this.name = name;
        this.seed = seed;
        this.random = new Random(seed);
        this.seatNames = distinct(seatNames);
        for (int i = 0; i < seatNames.size() / size; i++) {
            final String team = String.join(" & ", this.seatNames.subList(i * size, (i + 1) * size));
            players.add(new TournamentPlayer(new LobbyPlayerAi(team, null), i));
        }
        engine = switch (settings.structure()) {
            case SWISS -> new TournamentSwiss(players, 2);
            case SINGLE_ELIMINATION -> new TournamentBracket(players, 2);
            case ROUND_ROBIN -> new TournamentRoundRobin(players, 2);
            case GAUNTLET -> new TournamentGauntlet(players);
        };
        engine.setRandom(new Random(seed));
        final int rounds = rounds(settings.structure(), players.size(), settings.rounds());
        engine.setTotalRounds(rounds);
        this.settings = new Settings(settings.structure(), rounds, settings.games(), settings.ai(), settings.between(), settings.shape());
        engine.initializeTournament();
        afterPairing();
    }

    /** The names with a number added to each repeat, because a game tells its players apart by name. */
    private static List<String> distinct(final List<String> names) {
        final List<String> out = new ArrayList<>();
        for (final String n : names) {
            String name = n;
            for (int k = 2; out.contains(name); k++) {
                name = n + " " + k;
            }
            out.add(name);
        }
        return List.copyOf(out);
    }

    /** The rounds a structure plays for a field of the given size. Swiss plays as many as a bracket of that size would. */
    public static int defaultRounds(final Structure structure, final int entrants) {
        final int log2 = Math.max(1, (int) Math.ceil(Math.log(entrants) / Math.log(2)));
        return switch (structure) {
            case SWISS, SINGLE_ELIMINATION -> log2;
            case ROUND_ROBIN -> entrants % 2 == 0 ? entrants - 1 : entrants;
            case GAUNTLET -> entrants - 1;
        };
    }

    /** The round counts a player may choose for a field. Only Swiss offers a choice, and past a round robin's length it could only pair rematches. */
    public static List<Integer> roundChoices(final Structure structure, final int entrants) {
        return structure == Structure.SWISS ? IntStream.rangeClosed(2, defaultRounds(Structure.ROUND_ROBIN, entrants)).boxed().collect(Collectors.toList())
                : List.of(defaultRounds(structure, entrants));
    }

    /**
     * The rounds a field plays: wanted if it is one of the choices, the most there are if it is more, such as after seats were
     * removed, and otherwise the structure's own.
     */
    public static int rounds(final Structure structure, final int entrants, final int wanted) {
        final List<Integer> choices = roundChoices(structure, entrants);
        if (choices.contains(wanted)) {
            return wanted;
        }
        final int most = choices.isEmpty() ? 0 : choices.get(choices.size() - 1);
        return wanted > most && most > 0 ? most : defaultRounds(structure, entrants);
    }

    /**
     * Why seats on these teams cannot play a tournament of this structure and shape, or null. teamOf holds each seat's team. In a
     * shape with teams, each team must hold a team's seats. Otherwise the teams are not used.
     */
    public static String problem(final Structure structure, final MatchShape shape, final List<Integer> teamOf) {
        final int size = shape.teamSize();
        final String seats = shape.problem(teamOf.size());
        if (seats != null) {
            return seats;
        }
        if (size > 1 && teamOf.stream().collect(Collectors.groupingBy(t -> t, Collectors.counting())).values().stream().anyMatch(n -> n != size)) {
            return Localizer.getInstance().getMessage("lblTourneyTeamsOfTwo");
        }
        return structure.problem(teamOf.size() / size, size > 1);
    }

    /** Rebuilds a saved tournament by reporting its results again, from the same seed. */
    public static Tournament fromSaved(final Saved saved) {
        final Tournament t = new Tournament(saved.name(), saved.settings(), saved.entrants(), saved.seed());
        for (final LogLine result : saved.results()) {
            final TournamentPairing pairing = t.engine.getActivePairings().stream()
                    .filter(p -> p.getRound() == result.round() && entrants(p).equals(result.players())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("No match in round " + result.round() + " between " + result.players()));
            t.report(pairing, result.winner(), result.games().stream().mapToInt(Integer::intValue).toArray(), result.decided());
        }
        return t;
    }

    /** The tournament for saving. Byes are left out of the results, because pairing brings them back. */
    public synchronized Saved save() {
        final List<LogLine> results = log.stream().filter(l -> l.kind() == LogKind.RESULT && l.decided() != Decided.BYE).collect(Collectors.toList());
        return new Saved(name, settings, seed, seatNames, results);
    }

    public synchronized void rename(final String newName) {
        name = newName;
    }

    public synchronized Settings settings() {
        return settings;
    }

    public synchronized boolean isOver() {
        return engine.isTournamentOver();
    }

    public synchronized String seatName(final int seat) {
        return seatNames.get(seat);
    }

    /** An entrant's seats, a team's in turn. */
    public synchronized List<Integer> seats(final int entrant) {
        final int size = settings.shape().teamSize();
        return IntStream.range(entrant * size, (entrant + 1) * size).boxed().collect(Collectors.toList());
    }

    public synchronized String entrantName(final int entrant) {
        return players.get(entrant).getPlayer().getName();
    }

    public static boolean hasHuman(final TournamentPairing pairing) {
        return pairing.getPairedPlayers().stream().anyMatch(p -> p.getIndex() == 0);
    }

    /** The entrant numbers of a pairing's players, in the pairing's order. */
    public static List<Integer> entrants(final TournamentPairing pairing) {
        return pairing.getPairedPlayers().stream().map(TournamentPlayer::getIndex).collect(Collectors.toList());
    }

    public synchronized void setHumanReady(final boolean ready) {
        humanReady = ready;
    }

    /** The pairing the human plays this round, whether or not it is ready to start, or null. */
    public synchronized TournamentPairing humanPairing() {
        return waiting().stream().filter(Tournament::hasHuman).findFirst().orElse(null);
    }

    /** The match to run next: the human's once they are ready, otherwise the first AI match the player asked for. Null while a match is live. */
    public synchronized TournamentPairing next() {
        if (live != null) {
            return null;
        }
        final TournamentPairing human = humanPairing();
        if (human != null && humanReady) {
            return human;
        }
        final List<TournamentPairing> waiting = waiting();
        return queued.keySet().stream().filter(waiting::contains).findFirst().orElse(null);
    }

    /** The round's match at the given place in its list, or null. */
    public synchronized TournamentPairing pairing(final int round, final int index) {
        final List<TournamentPairing> pairings = pairingsOf(round);
        return index < 0 || index >= pairings.size() ? null : pairings.get(index);
    }

    /** Puts a waiting AI match in line to be played, simulated or watched. */
    public synchronized void queue(final TournamentPairing pairing, final boolean watch) {
        if (!hasHuman(pairing) && waiting().contains(pairing)) {
            queued.put(pairing, watch);
            stopped.remove(pairing);
        }
    }

    /** Puts every waiting AI match of the round in line to be simulated. */
    public synchronized void queueRound() {
        waiting().stream().filter(p -> !hasHuman(p)).forEach(p -> {
            queued.putIfAbsent(p, false);
            stopped.remove(p);
        });
    }

    public synchronized void unqueue(final TournamentPairing pairing) {
        queued.remove(pairing);
    }

    /** Whether a queued AI match is to be watched rather than simulated. */
    public synchronized boolean watched(final TournamentPairing pairing) {
        return Boolean.TRUE.equals(queued.get(pairing));
    }

    /** Puts a live AI match back to waiting, its games forgotten. forPlayer marks one stopped so the player's match could start. */
    public synchronized void stop(final TournamentPairing pairing, final boolean forPlayer) {
        if (live == pairing) {
            live = null;
        }
        queued.remove(pairing);
        if (forPlayer) {
            stopped.add(pairing);
        }
    }

    /** Marks a pairing as being played, at the given game and score, so the view can show it. */
    public synchronized void live(final TournamentPairing pairing, final int game, final int[] score, final boolean simulating) {
        live = pairing;
        liveGame = game;
        liveScore = score.clone();
        liveSimulating = simulating;
        liveTurn = 0;
    }

    public synchronized void progress(final TournamentPairing pairing, final int turn) {
        if (live == pairing) {
            liveTurn = turn;
        }
    }

    /** The pairing being played, or null. */
    public synchronized TournamentPairing live() {
        return live;
    }

    /** A result for a weighted match: the side with the higher strength wins most of the time, by a match-shaped score. strength is each entrant's. */
    private int[] weighted(final TournamentPairing pairing, final IntToDoubleFunction strength) {
        final List<Integer> who = entrants(pairing);
        final double first = strength.applyAsDouble(who.get(0));
        final double second = strength.applyAsDouble(who.get(1));
        final boolean firstWins = first == second ? random.nextBoolean()
                : (first > second) == (random.nextInt(100) < STRONGER_WINS_PERCENT);
        final int needed = settings.games() / 2 + 1;
        final int loser = random.nextInt(needed);
        return firstWins ? new int[] {needed, loser} : new int[] {loser, needed};
    }

    /** Records a match. winner is a position in the pairing. Byes that the next round brings are resolved at once. */
    public synchronized void report(final TournamentPairing pairing, final int winner, final int[] games, final Decided how) {
        if (live == pairing) {
            live = null;
        }
        if (hasHuman(pairing)) {
            humanReady = false;
        }
        queued.remove(pairing);
        stopped.remove(pairing);
        pairing.setResult(pairing.getPairedPlayers().get(winner), games);
        decided.put(pairing, how);
        log.add(new LogLine(LogKind.RESULT, pairing.getRound(), entrants(pairing), toList(games), winner, how));
        engine.reportMatchCompletion(pairing);
        afterPairing();
    }

    private void reportWeighted(final TournamentPairing pairing, final IntToDoubleFunction strength) {
        final int[] games = weighted(pairing, strength);
        report(pairing, games[0] > games[1] ? 0 : 1, games, Decided.WEIGHTED);
    }

    /** Records a simulated match. One whose simulation failed, given as null games, or ended level gets a weighted result. */
    public synchronized void reportSimulated(final TournamentPairing pairing, final int[] games, final IntToDoubleFunction strength) {
        if (games == null || games[0] == games[1]) {
            reportWeighted(pairing, strength);
        } else {
            report(pairing, games[0] > games[1] ? 0 : 1, games, Decided.SIMULATED);
        }
    }

    /** Records a match as one side saw it. side is its place in the pairing, and score holds its game wins first. */
    public synchronized void reportSide(final TournamentPairing pairing, final int side, final int[] score, final boolean won, final Decided how) {
        report(pairing, won ? side : 1 - side, inPairingOrder(side, score), how);
    }

    /** A score held with one side's game wins first, in the pairing's order instead. */
    public static int[] inPairingOrder(final int side, final int[] score) {
        return side == 0 ? score.clone() : new int[] {score[1], score[0]};
    }

    /** The game wins in a match: those of seat's side first, then the other side's. A drawn game counts for neither. */
    public static int[] score(final forge.game.Match match, final LobbyPlayer seat) {
        final int mine = match.getGamesWonBy(seat);
        return new int[] {mine, (int) match.getOutcomes().stream().filter(o -> !o.isDraw()).count() - mine};
    }

    /** The variants a match uses: the format's own, with Two-Headed Giant when the shape is played under it. */
    public synchronized Set<GameType> variants(final Set<GameType> format) {
        if (settings.shape() != MatchShape.TWO_HEADED_GIANT) {
            return format;
        }
        final Set<GameType> all = new HashSet<>(format);
        all.add(GameType.TwoHeadedGiant);
        return all;
    }

    /** Gives each waiting AI match of the current round a weighted result. A round they complete is paired, but not decided. */
    public synchronized void finishWeighted(final IntToDoubleFunction strength) {
        final int round = engine.getActiveRound();
        for (final TournamentPairing p : waiting()) {
            if (!hasHuman(p) && p.getRound() == round) {
                reportWeighted(p, strength);
            }
        }
    }

    private void afterPairing() {
        engine.getActivePairings().forEach(p -> made.putIfAbsent(p, made.size()));
        TournamentPairing bye;
        while ((bye = engine.getActivePairings().stream().filter(TournamentPairing::isBye).findFirst().orElse(null)) != null) {
            bye.setResult(bye.getPairedPlayers().get(0), new int[] {0});
            decided.put(bye, Decided.BYE);
            log.add(new LogLine(LogKind.RESULT, bye.getRound(), entrants(bye), List.of(0), 0, Decided.BYE));
            engine.reportMatchCompletion(bye);
            engine.getActivePairings().forEach(p -> made.putIfAbsent(p, made.size()));
        }
        final int round = engine.getActiveRound();
        if (!engine.isTournamentOver() && log.stream().noneMatch(l -> l.kind() == LogKind.PAIRED && l.round() == round)) {
            log.add(new LogLine(LogKind.PAIRED, round, List.of(), List.of(), -1, null));
        }
    }

    private List<TournamentPairing> waiting() {
        return engine.getActivePairings().stream().filter(p -> p != live && !p.isBye()).collect(Collectors.toList());
    }

    public synchronized TournamentView view() {
        final List<Entrant> entrants = new ArrayList<>();
        for (final TournamentPlayer p : players) {
            final boolean out = switch (settings.structure()) {
                case SINGLE_ELIMINATION -> !p.isActive();
                case GAUNTLET -> p.getIndex() == 0 && !p.isActive();
                default -> false;
            };
            entrants.add(new Entrant(p.getPlayer().getName(), p.getIndex() == 0, out));
        }
        final List<List<Match>> schedule = new ArrayList<>();
        final List<TournamentPairing> line = new ArrayList<>(queued.keySet());
        for (int round = 1; round <= settings.rounds(); round++) {
            final List<Match> matches = new ArrayList<>();
            for (final TournamentPairing p : pairingsOf(round)) {
                matches.add(match(p, line));
            }
            schedule.add(matches);
        }
        final List<Standing> standings = standings();
        final boolean over = engine.isTournamentOver();
        return new TournamentView(name, settings, entrants, engine.getActiveRound(), settings.rounds(), schedule, standings,
                List.copyOf(log), over, over ? champion(standings) : -1);
    }

    private List<TournamentPairing> pairingsOf(final int round) {
        final List<TournamentPairing> pairings = new ArrayList<>();
        if (round > engine.getActiveRound() || engine.getActiveRound() == 0) {
            if (engine instanceof TournamentRoundRobin rr && !engine.isTournamentOver()) {
                pairings.addAll(rr.pairingsForRound(round));
            }
            return pairings;
        }
        engine.getCompletedPairings().stream().filter(p -> p.getRound() == round).forEach(pairings::add);
        engine.getActivePairings().stream().filter(p -> p.getRound() == round).forEach(pairings::add);
        pairings.sort(Comparator.comparingInt(p -> made.getOrDefault(p, Integer.MAX_VALUE)));
        return pairings;
    }

    /** line is the queued AI matches in order. */
    private Match match(final TournamentPairing p, final List<TournamentPairing> line) {
        final Decided how = decided.get(p);
        final List<Integer> games = toList(p.getGamesWon());
        if (how != null) {
            final int winner = p.getPairedPlayers().indexOf(p.getWinner());
            return new Match(p.getRound(), entrants(p), games, winner, MatchState.DONE, how, 0, 0, 0);
        }
        if (p == live) {
            return new Match(p.getRound(), entrants(p), toList(liveScore), -1, liveSimulating ? MatchState.SIMULATING : MatchState.PLAYING, null, liveGame,
                    liveTurn, 0);
        }
        if (hasHuman(p)) {
            return new Match(p.getRound(), entrants(p), games, -1, humanReady ? MatchState.NEXT : MatchState.WAITING, null, 0, 0, 0);
        }
        final int place = line.indexOf(p) + 1;
        final MatchState state = place > 0 ? MatchState.QUEUED : stopped.contains(p) ? MatchState.STOPPED : MatchState.WAITING;
        return new Match(p.getRound(), entrants(p), games, -1, state, null, 0, 0, place);
    }

    /** Wins, losses and tiebreakers from the decided matches. Ordered by points, then opponents' match-win share, then game-win share. */
    private List<Standing> standings() {
        final int n = players.size();
        final int[] wins = new int[n];
        final int[] losses = new int[n];
        final int[] byes = new int[n];
        final int[] gamesWon = new int[n];
        final int[] gamesPlayed = new int[n];
        final List<List<Integer>> opponents = new ArrayList<>();
        final List<Mark[]> strips = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            opponents.add(new ArrayList<>());
            final Mark[] strip = new Mark[settings.rounds()];
            Arrays.fill(strip, Mark.NONE);
            strips.add(strip);
        }
        for (final Map.Entry<TournamentPairing, Decided> e : decided.entrySet()) {
            final TournamentPairing p = e.getKey();
            final List<Integer> who = entrants(p);
            final int[] games = p.getGamesWon();
            for (int k = 0; k < who.size(); k++) {
                final int i = who.get(k);
                final Mark mark;
                if (p.isBye()) {
                    byes[i]++;
                    mark = Mark.BYE;
                } else {
                    final boolean won = p.getWinner() == p.getPairedPlayers().get(k);
                    if (won) {
                        wins[i]++;
                    } else {
                        losses[i]++;
                    }
                    mark = won ? Mark.WON : Mark.LOST;
                    opponents.get(i).add(who.get(1 - k));
                    gamesWon[i] += games[k];
                    gamesPlayed[i] += games[0] + games[1];
                }
                if (p.getRound() <= settings.rounds()) {
                    strips.get(i)[p.getRound() - 1] = mark;
                }
            }
        }
        if (live != null) {
            for (final int i : entrants(live)) {
                strips.get(i)[live.getRound() - 1] = Mark.PLAYING;
            }
        }
        final double[] matchShare = new double[n];
        for (int i = 0; i < n; i++) {
            final int played = wins[i] + losses[i] + byes[i];
            matchShare[i] = played == 0 ? 0 : Math.max(FLOOR, (double) (wins[i] + byes[i]) / played);
        }
        final List<Standing> standings = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final double omw = opponents.get(i).stream().mapToDouble(o -> matchShare[o]).average().orElse(0);
            final double gw = gamesPlayed[i] == 0 ? 0 : Math.max(FLOOR, (double) gamesWon[i] / gamesPlayed[i]);
            standings.add(new Standing(i, wins[i] + byes[i], losses[i], byes[i], 3 * (wins[i] + byes[i]),
                    (int) Math.round(omw * 100), (int) Math.round(gw * 100), List.of(strips.get(i))));
        }
        standings.sort(Comparator.comparingInt(Standing::points).thenComparingInt(Standing::omw).thenComparingInt(Standing::gw).reversed());
        return standings;
    }

    private int champion(final List<Standing> standings) {
        return switch (settings.structure()) {
            case SINGLE_ELIMINATION -> engine.getCompletedPairings().stream().filter(p -> !p.isBye())
                    .reduce((a, b) -> b).map(p -> p.getWinner().getIndex()).orElse(-1);
            case GAUNTLET -> players.get(0).isActive() ? 0 : -1;
            default -> standings.isEmpty() ? -1 : standings.get(0).entrant();
        };
    }

    private static List<Integer> toList(final int[] values) {
        final List<Integer> list = new ArrayList<>(values.length);
        for (final int v : values) {
            list.add(v);
        }
        return list;
    }
}

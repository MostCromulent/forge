package forge.gamemodes.tournament;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import forge.game.GameOutcome;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.gamemodes.tournament.Tournament.Decided;
import forge.gamemodes.tournament.TournamentView.MatchState;
import forge.gamemodes.tournament.system.TournamentPairing;
import forge.player.GamePlayerUtil;
import forge.util.IHasForgeLog;

/**
 * Runs a tournament's matches one at a time and records their results. A human's match runs once every human in it is ready, and
 * an AI match once it is asked for. It simulates AI matches itself, and has its host open any other match on screen.
 * Only the tournament's results are saved, so a match that was running or in line waits again after a reload.
 */
public final class TournamentRunner implements IHasForgeLog {
    /** What a GUI does for the runner. Any thread may call it, never while holding the runner's lock. */
    public interface Host {
        /** Opens a match on screen: a human's, or an AI match to watch. The runner starts no other until told the player left it or it failed. */
        void open(TournamentPairing pairing);
        /** Saves the tournament and its decks. */
        void save();
        /** Shows the tournament's new view. */
        void changed();
    }

    private final Tournament tournament;
    private final TournamentDecks decks;
    private final Host host;
    private final Thread worker = new Thread(this::run, "Tournament runner");
    /** The match each ready human is ready for. */
    private final Map<Integer, TournamentPairing> ready = new HashMap<>();
    /** The AI matches asked for, in the order asked. The value is true for one to be watched. */
    private final Map<TournamentPairing, Boolean> queued = new LinkedHashMap<>();
    /** AI matches whose simulation was stopped so a human's match could start. */
    private final Set<TournamentPairing> stopped = Collections.newSetFromMap(new IdentityHashMap<>());
    /** The match running, or null. One on screen stays until the player leaves it, even once it is decided. */
    private TournamentPairing current;
    private boolean onScreen;
    /** Whether the simulation is being stopped for a human's match. */
    private boolean yielding;
    private int game;
    private int turn;
    private int[] score;
    private volatile boolean closed;

    public TournamentRunner(final Tournament tournament, final TournamentDecks decks, final Host host) {
        this.tournament = tournament;
        this.decks = decks;
        this.host = host;
        worker.setDaemon(true);
    }

    public void start() {
        worker.start();
    }

    /** Stops running matches, and waits until a game being simulated has ended. Host methods must not call it. */
    public void close() throws InterruptedException {
        closed = true;
        worker.interrupt();
        worker.join();
    }

    public Tournament tournament() {
        return tournament;
    }

    public TournamentDecks decks() {
        return decks;
    }

    /** Readies a human entrant for the match they have still to play this round, if any. It does not wait for a simulation. */
    public void ready(final int entrant) {
        synchronized (this) {
            final TournamentPairing pairing = tournament.pairingOf(entrant);
            if (pairing == null) {
                return;
            }
            ready.put(entrant, pairing);
            if (simulating() && humansReady(pairing)) {
                yielding = true;
                worker.interrupt();
            }
            notifyAll();
        }
        host.save();
        host.changed();
    }

    /** Puts a waiting AI match in line, to be watched on screen or simulated. */
    public void queue(final TournamentPairing pairing, final boolean watch) {
        synchronized (this) {
            if (tournament.hasHuman(pairing) || !waiting().contains(pairing)) {
                return;
            }
            queued.put(pairing, watch);
            stopped.remove(pairing);
            notifyAll();
        }
        host.changed();
    }

    /** Puts every waiting AI match of the round in line. One already asked for keeps its place. */
    public void simulateRound() {
        synchronized (this) {
            waitingAi().forEach(p -> {
                queued.putIfAbsent(p, false);
                stopped.remove(p);
            });
            notifyAll();
        }
        host.changed();
    }

    /** Takes an AI match out of the line, or stops its simulation. Its games are forgotten. */
    public void stop(final TournamentPairing pairing) {
        synchronized (this) {
            queued.remove(pairing);
            if (pairing == current && simulating()) {
                yielding = false;
                worker.interrupt();
            }
        }
        host.changed();
    }

    /** Gives each waiting AI match of the round a weighted result. One being played is left to finish. */
    public void finishWeighted() {
        synchronized (this) {
            queued.clear();
            waitingAi().forEach(p -> tournament.reportWeighted(p, decks.strengths(tournament)));
        }
        host.save();
        host.changed();
    }

    /** Takes the score of a match after each of its games, and the result once it is over. */
    public void gameEnded(final TournamentPairing pairing, final Match match) {
        final boolean over = match.isMatchOver();
        synchronized (this) {
            if (live() != pairing) {
                return;
            }
            game = match.getOutcomes().size() + 1;
            turn = 0;
            score = score(match);
            if (over) {
                tournament.report(pairing, score[0] > score[1] ? 0 : 1, score, tournament.hasHuman(pairing) ? Decided.PLAYED : Decided.SIMULATED);
            }
        }
        if (over) {
            host.save();
        }
        host.changed();
    }

    /** The entrant's player left the match on screen. If it is not decided they lose it, or an AI match they watched waits again. */
    public void left(final TournamentPairing pairing, final int entrant) {
        synchronized (this) {
            if (current != pairing) {
                return;
            }
            final int place = Tournament.entrants(pairing).indexOf(entrant);
            if (live() != null && place >= 0) {
                tournament.forfeit(pairing, place, score);
            }
            release();
        }
        host.save();
        host.changed();
    }

    /** A match could not be opened. It waits again, and its humans are no longer ready. */
    public void failedToOpen(final TournamentPairing pairing) {
        synchronized (this) {
            ready.keySet().removeAll(Tournament.entrants(pairing));
            release();
        }
        host.changed();
    }

    /** The match on screen, or null. */
    public synchronized TournamentPairing onScreen() {
        return onScreen ? current : null;
    }

    public synchronized TournamentView view() {
        final List<TournamentPairing> line = line();
        return tournament.view(p -> row(p, line));
    }

    private TournamentView.Match row(final TournamentPairing p, final List<TournamentPairing> line) {
        if (p == current) {
            return new TournamentView.Match(p.getRound(), Tournament.entrants(p), Tournament.toList(score), -1,
                    onScreen ? MatchState.PLAYING : MatchState.SIMULATING, null, game, turn, 0);
        }
        final int place = line.indexOf(p) + 1;
        final MatchState state = humansReady(p) ? MatchState.NEXT : place > 0 ? MatchState.QUEUED
                : stopped.contains(p) ? MatchState.STOPPED : MatchState.WAITING;
        return Tournament.undecidedMatch(p, state, place);
    }

    private boolean humansReady(final TournamentPairing pairing) {
        return tournament.hasHuman(pairing)
                && Tournament.entrants(pairing).stream().filter(tournament::isHuman).allMatch(e -> ready.get(e) == pairing);
    }

    private List<TournamentPairing> waiting() {
        return tournament.undecided().stream().filter(p -> p != current).collect(Collectors.toList());
    }

    private List<TournamentPairing> waitingAi() {
        return waiting().stream().filter(p -> !tournament.hasHuman(p)).collect(Collectors.toList());
    }

    /** The AI matches asked for that have still to be played, in order. */
    private List<TournamentPairing> line() {
        final List<TournamentPairing> line = new ArrayList<>(queued.keySet());
        line.retainAll(waiting());
        return line;
    }

    private boolean simulating() {
        return current != null && !onScreen;
    }

    /** The running match if it has no result yet, or null. */
    private TournamentPairing live() {
        return tournament.undecided().contains(current) ? current : null;
    }

    /** Each side's game wins, in the pairing's order, which is how {@link TournamentDecks#players} numbers the teams. */
    private static int[] score(final Match match) {
        final int[] won = new int[2];
        for (final GameOutcome outcome : match.getOutcomes()) {
            final RegisteredPlayer winner = outcome.getWinningPlayer();
            if (winner != null) {
                won[winner.getTeamNumber()]++;
            }
        }
        return won;
    }

    /** Starts the next match: a human's once they are ready, otherwise the first in line. Null if one is running or none can run. */
    synchronized TournamentPairing begin() {
        if (current != null) {
            return null;
        }
        current = Stream.concat(waiting().stream().filter(this::humansReady), line().stream()).findFirst().orElse(null);
        if (current != null) {
            onScreen = tournament.hasHuman(current) || queued.get(current);
            yielding = false;
            game = 1;
            turn = 0;
            score = new int[2];
        }
        return current;
    }

    /** Ends the running match's turn. If it has no result it waits again, out of the line. */
    synchronized void release() {
        if (yielding) {
            stopped.add(current);
        }
        queued.remove(current);
        current = null;
        onScreen = false;
        yielding = false;
        notifyAll();
    }

    private synchronized TournamentPairing awaitNext() throws InterruptedException {
        TournamentPairing next;
        while ((next = closed ? null : begin()) == null) {
            wait();
        }
        return next;
    }

    private void run() {
        while (!closed) {
            final TournamentPairing next;
            try {
                next = awaitNext();
            } catch (final InterruptedException ex) {
                return;
            }
            host.changed();
            if (onScreen() == next) {
                host.open(next);
            } else {
                simulate(next);
            }
        }
    }

    /** Simulates a match. One that fails, or that ends level because its games were drawn, gets a weighted result. */
    private void simulate(final TournamentPairing pairing) {
        boolean interrupted = false;
        try {
            final Match match = new Match(decks.rules(tournament), decks.players(tournament, pairing,
                    seat -> GamePlayerUtil.createAiPlayer(tournament.seatName(seat), 0, 0)), "Tournament simulation");
            TournamentSimulation.play(match, () -> gameEnded(pairing, match), t -> {
                synchronized (this) {
                    turn = t;
                }
                host.changed();
            });
        } catch (final InterruptedException ex) {
            interrupted = true;
        } catch (final RuntimeException ex) {
            guiLog.error(ex, "A simulated tournament match failed, so it gets a weighted result");
        }
        final boolean weighted;
        synchronized (this) {
            weighted = !interrupted && live() != null;
            if (weighted) {
                tournament.reportWeighted(pairing, decks.strengths(tournament));
            }
            yielding &= interrupted;
            release();
            // A stop that came as the match ended must not reach the next one
            Thread.interrupted();
        }
        if (weighted) {
            host.save();
        }
        host.changed();
    }
}

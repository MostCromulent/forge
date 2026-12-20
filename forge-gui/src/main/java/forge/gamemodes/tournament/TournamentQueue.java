package forge.gamemodes.tournament;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntToDoubleFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import forge.gamemodes.tournament.TournamentView.Match;
import forge.gamemodes.tournament.TournamentView.MatchState;
import forge.gamemodes.tournament.system.TournamentPairing;

/**
 * Which of a tournament's matches a host plays next, one at a time, and the progress of the one being played. A human's match
 * runs once every human in it is ready, and an AI match once it is asked for. None of this is saved. It is kept by match, so a
 * match leaves the queue when the tournament has its result. Every method is synchronized, as {@link Tournament}'s are.
 */
public final class TournamentQueue {
    private final Tournament tournament;
    /** The match each ready human is ready for. */
    private final Map<Integer, TournamentPairing> ready = new HashMap<>();
    /** The AI matches asked for, in the order asked. The value is true for one to be watched. */
    private final Map<TournamentPairing, Boolean> queued = new LinkedHashMap<>();
    /** AI matches whose simulation was stopped so a human's match could start. */
    private final Set<TournamentPairing> stopped = Collections.newSetFromMap(new IdentityHashMap<>());
    private TournamentPairing live;
    private int liveGame;
    private int[] liveScore = new int[2];
    private boolean liveSimulating;
    private int liveTurn;

    public TournamentQueue(final Tournament tournament) {
        this.tournament = tournament;
    }

    public Tournament tournament() {
        return tournament;
    }

    /** Readies a human entrant for the match they have still to play this round, if any, or takes that back. */
    public synchronized void setReady(final int entrant, final boolean isReady) {
        if (isReady) {
            ready.put(entrant, tournament.pairingOf(entrant));
        } else {
            ready.remove(entrant);
        }
    }

    private boolean humansReady(final TournamentPairing pairing) {
        return tournament.hasHuman(pairing)
                && Tournament.entrants(pairing).stream().filter(tournament::isHuman).allMatch(e -> ready.get(e) == pairing);
    }

    private List<TournamentPairing> waiting() {
        return tournament.undecided().stream().filter(p -> p != live).collect(Collectors.toList());
    }

    /** The AI matches asked for that have still to be played, in order. */
    private List<TournamentPairing> line() {
        final List<TournamentPairing> line = new ArrayList<>(queued.keySet());
        line.retainAll(waiting());
        return line;
    }

    /** The match to run next: a human's once they are ready, otherwise the first AI match asked for. Null while a match is live. */
    public synchronized TournamentPairing next() {
        return live() != null ? null
                : Stream.concat(waiting().stream().filter(this::humansReady), line().stream()).findFirst().orElse(null);
    }

    /** Puts a waiting AI match in line to be played, simulated or watched. */
    public synchronized void queue(final TournamentPairing pairing, final boolean watch) {
        if (!tournament.hasHuman(pairing) && waiting().contains(pairing)) {
            queued.put(pairing, watch);
            stopped.remove(pairing);
        }
    }

    /** Puts every waiting AI match of the round in line to be simulated. */
    public synchronized void queueRound() {
        waiting().stream().filter(p -> !tournament.hasHuman(p)).forEach(p -> {
            queued.putIfAbsent(p, false);
            stopped.remove(p);
        });
    }

    public synchronized void unqueue(final TournamentPairing pairing) {
        queued.remove(pairing);
    }

    /** Takes every AI match out of the line. One being played goes on. */
    public synchronized void clear() {
        queued.clear();
    }

    /** Whether a queued AI match is to be watched rather than simulated. */
    public synchronized boolean watched(final TournamentPairing pairing) {
        return Boolean.TRUE.equals(queued.get(pairing));
    }

    /** Puts a live match back to waiting, its games forgotten. forHuman marks one stopped so a human's match could start. */
    public synchronized void stop(final TournamentPairing pairing, final boolean forHuman) {
        if (live == pairing) {
            live = null;
        }
        queued.remove(pairing);
        if (forHuman) {
            stopped.add(pairing);
        }
    }

    /** Marks a match as being played, at the given game and score, so the view can show it. */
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

    /** The match being played, or null. */
    public synchronized TournamentPairing live() {
        return tournament.undecided().contains(live) ? live : null;
    }

    /** Gives each waiting AI match of the current round a weighted result. One being played is left to finish. */
    public synchronized void finishWeighted(final IntToDoubleFunction strength) {
        tournament.finishWeighted(strength, live);
    }

    public synchronized TournamentView view() {
        final List<TournamentPairing> line = line();
        return tournament.view(p -> match(p, line));
    }

    private Match match(final TournamentPairing p, final List<TournamentPairing> line) {
        if (p == live) {
            return new Match(p.getRound(), Tournament.entrants(p), Tournament.toList(liveScore), -1,
                    liveSimulating ? MatchState.SIMULATING : MatchState.PLAYING, null, liveGame, liveTurn, 0);
        }
        final int place = line.indexOf(p) + 1;
        final MatchState state = humansReady(p) ? MatchState.NEXT : place > 0 ? MatchState.QUEUED
                : stopped.contains(p) ? MatchState.STOPPED : MatchState.WAITING;
        return new Match(p.getRound(), Tournament.entrants(p), Tournament.toList(p.getGamesWon()), -1, state, null, 0, 0, place);
    }
}

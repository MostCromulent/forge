package forge.gamemodes.tournament;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameRules;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;

/** Plays a match between AI players with no one watching, as the command-line simulation does. */
public final class TournamentSimulation {
    private TournamentSimulation() {
    }

    private static final int STOP_WAIT_SECONDS = 10;
    private static final int PROGRESS_MILLIS = 500;


    /**
     * Plays games until the match is over and returns each player's game wins in the order of players. afterGame is told the
     * number of the game that ended and the score so far. turn is told the turn the game being played has reached, every half
     * second. A game that runs past the rules' time limit is ended as a draw, and a
     * match that keeps drawing stops after twice its length, so the result can be a tie.
     * Interrupting the calling thread ends the game being played and throws.
     */
    public static int[] play(final GameRules rules, final List<RegisteredPlayer> players, final BiConsumer<Integer, int[]> afterGame,
            final IntConsumer turn) throws InterruptedException {
        final Match match = new Match(rules, players, "Tournament simulation");
        final int[] won = new int[players.size()];
        int game = 0;
        while (!match.isMatchOver() && game < 2 * rules.getGamesPerMatch()) {
            final Game g = match.createGame();
            g.setNoGUIUser();
            final Thread runner = new Thread(() -> match.startGame(g), "Tournament simulation");
            runner.setDaemon(true);
            runner.start();
            final long until = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(rules.getSimTimeout());
            try {
                while (runner.isAlive() && System.currentTimeMillis() < until) {
                    runner.join(PROGRESS_MILLIS);
                    if (runner.isAlive()) {
                        turn.accept(g.getPhaseHandler().getTurn());
                    }
                }
            } catch (final InterruptedException ex) {
                // Stopped from outside: the game ends here, so its thread does not play on unseen
                end(g, runner);
                throw ex;
            }
            if (runner.isAlive()) {
                end(g, runner);
            }
            game++;
            final LobbyPlayer winner = g.getOutcome() == null || g.getOutcome().isDraw() ? null : g.getOutcome().getWinningLobbyPlayer();
            for (int i = 0; i < players.size(); i++) {
                if (players.get(i).getPlayer().equals(winner)) {
                    won[i]++;
                }
            }
            afterGame.accept(game, won.clone());
        }
        return won;
    }

    /** Ends a game as a draw. A game stuck where it never looks at that is left to its daemon thread, so the match is not held up. */
    private static void end(final Game g, final Thread runner) throws InterruptedException {
        g.setGameOver(GameEndReason.Draw);
        runner.interrupt();
        runner.join(TimeUnit.SECONDS.toMillis(STOP_WAIT_SECONDS));
    }
}

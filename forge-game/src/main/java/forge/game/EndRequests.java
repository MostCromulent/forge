package forge.game;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Requests to end the game for a player or for everyone, such as a concession or an agreed draw. Players make them on
 * their own threads, while the engine thread may be reading the game, so they wait here until it can apply them. Undo
 * does not restore this class, so requests still waiting are kept.
 */
public final class EndRequests {
    private final Game game;
    private final Queue<Runnable> waiting = new ConcurrentLinkedQueue<>();

    EndRequests(final Game game) {
        this.game = game;
    }

    public void add(final Runnable request) {
        waiting.add(request);
    }

    /** Applies the requests in the order they were made, until one of them ends the game. */
    public void apply() {
        Runnable request;
        while (!game.isGameOver() && (request = waiting.poll()) != null) {
            request.run();
        }
    }
}

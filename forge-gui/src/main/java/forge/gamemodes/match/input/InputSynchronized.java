package forge.gamemodes.match.input;

public interface InputSynchronized extends Input {
    void awaitLatchRelease();
    void relaseLatchWhenGameIsOver();
    /** Has the waiting thread apply the end requests. */
    void wake();

    void stop();
}

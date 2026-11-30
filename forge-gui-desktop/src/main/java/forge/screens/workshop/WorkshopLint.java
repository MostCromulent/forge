package forge.screens.workshop;

import java.util.ArrayList;
import java.util.List;

import forge.gui.FThreads;
import forge.gui.card.CardScriptParams;
import forge.gui.card.EngineParams;

/**
 * The params the Workshop lints with. The declarations alone leave most lines unchecked, so the engine's
 * bytecode is scanned once in the background, as the lint tests do, and replaces them when ready.
 */
public final class WorkshopLint {

    private static volatile CardScriptParams scanned;
    private static boolean started;
    private static final List<Runnable> waiting = new ArrayList<>();

    private WorkshopLint() { }

    public static CardScriptParams params() {
        final CardScriptParams p = scanned;
        return p != null ? p : CardScriptParams.get();
    }

    public static boolean isScanned() {
        return scanned != null;
    }

    /** Starts the scan once. {@code onReady} runs on the EDT when it finishes, or at once if it has. */
    public static synchronized void start(final Runnable onReady) {
        if (scanned != null) {
            FThreads.invokeInEdtLater(onReady);
            return;
        }
        waiting.add(onReady);
        if (started) {
            return;
        }
        started = true;
        final Thread thread = new Thread(() -> {
            final CardScriptParams result = EngineParams.get().cardScriptParams();
            final List<Runnable> ready;
            synchronized (WorkshopLint.class) {
                scanned = result;
                ready = new ArrayList<>(waiting);
                waiting.clear();
            }
            ready.forEach(FThreads::invokeInEdtLater);
        }, "Workshop param scan");
        thread.setDaemon(true);
        thread.start();
    }
}

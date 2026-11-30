package forge.screens.workshop;

import java.util.concurrent.CompletableFuture;

import forge.gui.FThreads;
import forge.gui.card.CardScriptParams;
import forge.gui.card.EngineParams;

/**
 * The params the Workshop lints with. The declarations alone leave most lines unchecked, so the engine's
 * bytecode is scanned once in the background, as the lint tests do, and replaces them when ready.
 */
public final class WorkshopLint {

    private static volatile CompletableFuture<CardScriptParams> scan;

    private WorkshopLint() { }

    public static CardScriptParams params() {
        return isScanned() ? scan.join() : CardScriptParams.get();
    }

    public static boolean isScanned() {
        final CompletableFuture<CardScriptParams> s = scan;
        return s != null && s.isDone() && !s.isCompletedExceptionally();
    }

    /** Starts the scan once. {@code onReady} runs on the EDT when it finishes, or at once if it has. */
    public static synchronized void start(final Runnable onReady) {
        if (scan == null) {
            scan = CompletableFuture.supplyAsync(() -> EngineParams.get().cardScriptParams());
        }
        scan.thenRun(() -> FThreads.invokeInEdtLater(onReady));
    }
}

package forge.gamemodes.match.input;

import forge.util.IHasForgeLog;
import forge.gamemodes.match.Selection;
import forge.gui.FThreads;
import forge.gui.error.BugReporter;
import forge.player.PlayerControllerHuman;

import java.util.concurrent.CountDownLatch;

public abstract class InputSyncronizedBase extends InputBase implements InputSynchronized, IHasForgeLog {

    private static final long serialVersionUID = 8756177361251703052L;
    private volatile boolean done;
    private volatile CountDownLatch wakeLatch = new CountDownLatch(1);

    public InputSyncronizedBase(final PlayerControllerHuman controller) {
        super(controller);
    }

    @Override
    public void awaitLatchRelease() {
        FThreads.assertExecutedByEdt(false);
        netLog.trace("awaitLatchRelease() starting on {}, thread = {}", this.getClass().getSimpleName(), Thread.currentThread().getName());
        try {
            // Each latch is taken before the checks, so a wake during them ends the wait at once
            for (CountDownLatch next = wakeLatch; !done; next = wakeLatch) {
                // While a payment is busy, its mana ability resolves on another thread
                if (!isBusy()) {
                    getController().getGame().getEndRequests().apply();
                }
                getController().getGui().awaitInput(next);
            }
        } catch (final InterruptedException e) {
            BugReporter.reportException(e);
        }
        netLog.trace("awaitLatchRelease() UNBLOCKED on {}, thread = {}", this.getClass().getSimpleName(), Thread.currentThread().getName());
    }

    @Override
    public final synchronized void wake() {
        final CountDownLatch current = wakeLatch;
        wakeLatch = new CountDownLatch(1);
        current.countDown();
    }

    @Override
    public final void relaseLatchWhenGameIsOver() {
        done = true;
        wake();
    }

    public void showAndWait() {
        if (getController().hasLeft()) {
            return;
        }
        getController().getInputQueue().setInput(this);
        awaitLatchRelease();
    }

    @Override
    public final void stop() {
        onStop();
        getController().getGui().setSelection(Selection.ofChosen(getController().getKeptMarks()));

        // ensure input won't accept any user actions.
        getController().getGui().invokeInInputThreadNowOrLater(this::setFinished);

        // thread irrelevant
        if (getController().getInputQueue().getInput() != null) {
            getController().getInputQueue().removeInput(InputSyncronizedBase.this);
        }
        done = true;
        wake();
    }

    protected void onStop() { }
}

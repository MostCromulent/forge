package forge.screens.workshop.views;

import java.awt.Dimension;
import java.awt.Rectangle;

import javax.swing.JPanel;
import javax.swing.Scrollable;

/** Follows the viewport's width, so its rows wrap instead of scrolling sideways. */
class TrackingPanel extends JPanel implements Scrollable {
    @Override
    public Dimension getPreferredScrollableViewportSize() {
        return getPreferredSize();
    }

    @Override
    public int getScrollableUnitIncrement(final Rectangle r, final int orientation, final int direction) {
        return 12;
    }

    @Override
    public int getScrollableBlockIncrement(final Rectangle r, final int orientation, final int direction) {
        return r.height;
    }

    @Override
    public boolean getScrollableTracksViewportWidth() {
        return true;
    }

    @Override
    public boolean getScrollableTracksViewportHeight() {
        return false;
    }
}

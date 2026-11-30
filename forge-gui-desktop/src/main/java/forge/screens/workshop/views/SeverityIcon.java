package forge.screens.workshop.views;

import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;

import javax.swing.Icon;

import forge.gui.card.CardScriptLinter.Severity;

/** An error is a circle and a warning a triangle, so the two differ by shape as well as colour. */
final class SeverityIcon implements Icon {

    private final Severity severity;
    private final int size;

    SeverityIcon(final Severity severity, final int size) {
        this.severity = severity;
        this.size = size;
    }

    static void paint(final Graphics g0, final Severity severity, final int x, final int y, final int size) {
        final Graphics2D g = (Graphics2D) g0.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        if (severity == Severity.ERROR) {
            g.setColor(WorkshopStyle.ERROR);
            g.fillOval(x, y, size, size);
        } else {
            g.setColor(WorkshopStyle.WARNING);
            g.fillPolygon(new Polygon(new int[] {x + size / 2, x + size, x}, new int[] {y, y + size, y + size}, 3));
        }
        g.dispose();
    }

    @Override
    public void paintIcon(final Component c, final Graphics g, final int x, final int y) {
        paint(g, severity, x, y, size);
    }

    @Override
    public int getIconWidth() {
        return size;
    }

    @Override
    public int getIconHeight() {
        return size;
    }
}

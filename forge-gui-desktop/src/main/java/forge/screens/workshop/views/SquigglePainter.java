package forge.screens.workshop.views;

import java.awt.Color;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.Shape;

import javax.swing.text.BadLocationException;
import javax.swing.text.JTextComponent;
import javax.swing.text.LayeredHighlighter;
import javax.swing.text.Position;
import javax.swing.text.View;

/** Underlines a problem: wavy for an error, dotted for a warning, so they differ by more than colour. */
final class SquigglePainter extends LayeredHighlighter.LayerPainter {

    private final Color color;
    private final boolean wavy;

    SquigglePainter(final Color color, final boolean wavy) {
        this.color = color;
        this.wavy = wavy;
    }

    @Override
    public void paint(final Graphics g, final int p0, final int p1, final Shape bounds, final JTextComponent c) {
        // only paintLayer is called for a LayeredHighlighter
    }

    @Override
    public Shape paintLayer(final Graphics g, final int p0, final int p1, final Shape viewBounds,
                            final JTextComponent editor, final View view) {
        final Rectangle r;
        try {
            final Shape s = view.modelToView(p0, Position.Bias.Forward, p1, Position.Bias.Backward, viewBounds);
            r = s instanceof Rectangle rect ? rect : s.getBounds();
        } catch (final BadLocationException e) {
            return null;
        }
        g.setColor(color);
        final int y = r.y + r.height - 2;
        if (!wavy) {
            for (int x = r.x; x < r.x + r.width; x += 3) {
                g.fillRect(x, y - 1, 2, 2);
            }
            return r;
        }
        for (int x = r.x; x < r.x + r.width; x += 4) {
            g.drawLine(x, y, x + 2, y - 2);
            g.drawLine(x + 2, y - 2, x + 4, y);
        }
        return r;
    }
}

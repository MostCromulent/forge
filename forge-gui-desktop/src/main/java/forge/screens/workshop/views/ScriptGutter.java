package forge.screens.workshop.views;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.Rectangle2D;
import java.util.HashMap;
import java.util.Map;

import javax.swing.JComponent;
import javax.swing.text.BadLocationException;
import javax.swing.text.Element;
import javax.swing.text.JTextComponent;

import forge.gui.card.CardScriptLinter.Severity;

/** Line numbers beside the script, with a dot on each line that has a finding. */
final class ScriptGutter extends JComponent {

    private static final int WIDTH = 54;

    private final JTextComponent text;
    private final Color numberColor;
    private final Map<Integer, Severity> marks = new HashMap<>();

    ScriptGutter(final JTextComponent text, final Color numberColor) {
        this.text = text;
        this.numberColor = numberColor;
        setFont(text.getFont());
        setOpaque(false);
    }

    void setMarks(final Map<Integer, Severity> lineMarks) {
        marks.clear();
        marks.putAll(lineMarks);
        repaint();
    }

    @Override
    public Dimension getPreferredSize() {
        return new Dimension(WIDTH, text.getPreferredSize().height);
    }

    @Override
    protected void paintComponent(final Graphics g0) {
        final Graphics2D g = (Graphics2D) g0;
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setFont(text.getFont());
        final FontMetrics fm = g.getFontMetrics();
        final Rectangle clip = g.getClipBounds();
        final Element root = text.getDocument().getDefaultRootElement();
        for (int i = 0; i < root.getElementCount(); i++) {
            final Rectangle2D r;
            try {
                r = text.modelToView2D(root.getElement(i).getStartOffset());
            } catch (final BadLocationException e) {
                continue;
            }
            if (r == null || r.getMaxY() < clip.y || r.getY() > clip.y + clip.height) {
                continue;
            }
            final int line = i + 1;
            final int baseline = (int) r.getY() + fm.getAscent();
            final String n = String.valueOf(line);
            g.setColor(numberColor);
            g.drawString(n, WIDTH - 22 - fm.stringWidth(n), baseline);
            final Severity s = marks.get(line);
            if (s != null) {
                final int d = 8;
                SeverityIcon.paint(g, s, WIDTH - 15, (int) (r.getY() + (fm.getHeight() - d) / 2), d);
            }
        }
    }
}

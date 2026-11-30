package forge.screens.workshop.views;

import java.awt.Color;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.util.Arrays;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.JLabel;

import forge.toolbox.FSkin;

/**
 * The Workshop's one type size and its colours. Text follows the user's font size preference. Script
 * text everywhere uses one fixed-width font at the same size, and secondary text differs only in colour.
 */
final class WorkshopStyle {

    static final int BODY = FSkin.getRelativeFontSize(12);
    /** Extra space between lines, as a fraction of the line height, shared by the script and the findings. */
    static final float LINE_SPACING = 0.25f;

    /** A skin with dark text has a light background, where the script colours must be darker to read. */
    private static final boolean LIGHT = !FSkin.isColorBright(FSkin.getColor(FSkin.Colors.CLR_TEXT).getColor());

    static final Color ERROR = LIGHT ? new Color(196, 43, 28) : new Color(255, 107, 94);
    static final Color WARNING = LIGHT ? new Color(166, 110, 0) : new Color(242, 193, 78);
    static final Color SET = LIGHT ? new Color(30, 120, 50) : new Color(127, 209, 139);
    static final Color KEY = LIGHT ? new Color(25, 95, 160) : new Color(140, 195, 236);
    static final Color PARAM = LIGHT ? new Color(120, 60, 190) : new Color(199, 163, 255);
    static final Color TEXT_VALUE = LIGHT ? new Color(40, 115, 55) : new Color(154, 214, 160);
    static final Color CURRENT_LINE = FSkin.getColor(FSkin.Colors.CLR_TEXT).alphaColor(16).getColor();

    // the logical "Monospaced" font is Courier on Windows, thin and unlike the rest of the skin
    private static final String CODE_FAMILY = pickCodeFamily();
    private static final Font CODE = new Font(CODE_FAMILY, Font.PLAIN, BODY);

    private WorkshopStyle() { }

    private static String pickCodeFamily() {
        final List<String> installed = Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames());
        for (final String family : List.of("Consolas", "DejaVu Sans Mono", "Menlo", "Liberation Mono")) {
            if (installed.contains(family)) {
                return family;
            }
        }
        return Font.MONOSPACED;
    }

    static Font code() {
        return CODE;
    }

    static String codeFamily() {
        return CODE_FAMILY;
    }

    static Font body() {
        return FSkin.getFont().getBaseFont();
    }

    static Color text() {
        return FSkin.getColor(FSkin.Colors.CLR_TEXT).getColor();
    }

    /**
     * A label in the given font and colour. Labels are measured with whole-pixel glyph widths but painted
     * with fractional ones, so a little room on the right keeps their last letter from being cut.
     */
    static JLabel label(final String text, final Font font, final Color color) {
        final JLabel label = new JLabel(text);
        label.setFont(font);
        label.setForeground(color);
        label.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
        return label;
    }

    /**
     * The width text takes when painted on this screen: its scaling and fractional glyph widths make it
     * wider than the whole-pixel width Swing lays labels out with.
     */
    static int paintedWidth(final Font font, final String text) {
        final AffineTransform screen = GraphicsEnvironment.isHeadless() ? new AffineTransform()
            : GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration().getDefaultTransform();
        final FontRenderContext frc = new FontRenderContext(screen, true, true);
        return (int) Math.ceil(new TextLayout(text, font, frc).getAdvance()) + 2;
    }

    /** The text colour mixed towards grey, opaque so it also works as an HTML colour in the folder tree. */
    static Color muted() {
        final Color c = text();
        return new Color((c.getRed() * 2 + 128) / 3, (c.getGreen() * 2 + 128) / 3, (c.getBlue() * 2 + 128) / 3);
    }
}

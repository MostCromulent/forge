package forge.screens.workshop.views;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Insets;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextPane;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

import forge.gui.card.CardScriptLinter.Finding;
import forge.gui.card.CardScriptLinter.Severity;
import forge.gui.framework.DragCell;
import forge.gui.framework.DragTab;
import forge.gui.framework.EDocID;
import forge.gui.framework.IVDoc;
import forge.screens.workshop.LintText;
import forge.screens.workshop.controllers.CCardProblems;
import forge.screens.workshop.controllers.LintResult;
import forge.toolbox.FScrollPane;
import forge.util.Localizer;
import net.miginfocom.swing.MigLayout;

/**
 * The card script's linter findings, one sentence each. A row's line number jumps to the line; its fix
 * applies the replacement the linter suggests.
 */
public enum VCardProblems implements IVDoc<CCardProblems> {
    SINGLETON_INSTANCE;

    private DragCell parentCell;
    private final DragTab tab = new DragTab(Localizer.getInstance().getMessage("lblWorkshopProblems"));
    private final TrackingPanel rows = new TrackingPanel();
    private final FScrollPane scroll = new FScrollPane(rows, false);
    private IntConsumer onLine = n -> { };
    private Consumer<Finding> onFix = f -> { };
    private LintResult shown;

    VCardProblems() {
        rows.setOpaque(false);
        rows.setLayout(new MigLayout("insets 4 8 8 8, gapx 8, gapy 0, wrap 3"));
        // the sentences wrap to the panel's width, so they are laid out again when it changes
        scroll.getViewport().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                if (shown != null) {
                    show(shown);
                }
            }
        });
    }

    public void setOnLine(final IntConsumer onLine0) {
        onLine = onLine0;
    }

    public void setOnFix(final Consumer<Finding> onFix0) {
        onFix = onFix0;
    }

    public void show(final LintResult result) {
        shown = result;
        final List<Finding> findings = new ArrayList<>(result.findings());
        findings.sort(Comparator.comparing((Finding f) -> f.severity() != Severity.ERROR).thenComparingInt(Finding::line));
        final long errors = findings.stream().filter(f -> f.severity() == Severity.ERROR).count();
        final long warnings = findings.size() - errors;
        tab.setText(findings.isEmpty() ? msg("lblWorkshopProblems")
            : msg("lblWorkshopProblems") + " (" + count("lblWorkshopErrorCount", errors) + ", "
                + count("lblWorkshopWarningCount", warnings) + ")");

        rows.removeAll();
        String summary = result.text().isBlank() ? msg("lblWorkshopEmptyHint") : errors > 0 ? msg("lblWorkshopHasErrors")
            : warnings > 0 ? msg("lblWorkshopOnlyWarnings") : msg("lblWorkshopNoProblems");
        if (!result.scanned()) {
            summary += " " + msg("lblWorkshopScanLoading");
        }
        rows.add(WorkshopStyle.label("", WorkshopStyle.body(), WorkshopStyle.text()), "gaptop 4");

        int lineWidth = 0;
        final List<JLabel> lines = new ArrayList<>();
        for (final Finding f : findings) {
            final JLabel line = plain(msg("lblWorkshopLine", f.line()), WorkshopStyle.muted());
            line.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            line.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(final MouseEvent e) {
                    onLine.accept(f.line());
                }
            });
            lineWidth = Math.max(lineWidth, line.getPreferredSize().width);
            lines.add(line);
        }
        final int dotWidth = Math.max(severity(Severity.ERROR).getPreferredSize().width, severity(Severity.WARN).getPreferredSize().width);
        // the text takes what the severity and line columns, the gaps and the insets leave
        final int textWidth = Math.max(160, scroll.getViewport().getWidth() - 16 - dotWidth - lineWidth - 2 * 8 - 4);
        rows.add(wrapped(summary, WorkshopStyle.muted(), textWidth + lineWidth + 8), "span 2, gaptop 4");

        for (int i = 0; i < findings.size(); i++) {
            final Finding f = findings.get(i);
            final JTextPane text = text(f, textWidth, () -> onFix.accept(f));
            final JLabel severity = severity(f.severity());
            // drop the labels so their baseline meets the first line of the description
            final int drop = Math.max(0, firstBaseline(text) - severity.getBaseline(dotWidth, severity.getPreferredSize().height));
            rows.add(severity, "aligny top, w " + dotWidth + "!, gaptop " + (10 + drop));
            rows.add(lines.get(i), "aligny top, w " + lineWidth + "!, gaptop " + (10 + drop));
            rows.add(text, "aligny top, w " + textWidth + "!, gaptop 10");
        }
        rows.revalidate();
        rows.repaint();
        SwingUtilities.invokeLater(() -> scroll.getVerticalScrollBar().setValue(0));
    }

    /**
     * The sentence and its detail as one paragraph, wrapped to {@code width}; code in the script font.
     * Where the linter suggests a replacement, the suggestion in the sentence is a link that applies it.
     */
    private static JTextPane text(final Finding f, final int width, final Runnable fix) {
        final JTextPane pane = textPane();
        pane.setToolTipText(f.code());
        final StyledDocument d = pane.getStyledDocument();
        final String suggestion = LintText.suggestion(f);
        append(d, LintText.sentence(f), WorkshopStyle.text(), suggestion);
        String detail = LintText.hint(f);
        if (suggestion != null) {
            detail = (detail.isEmpty() ? "" : detail + " ") + msg("lblWorkshopClickToFix");
        }
        if (!detail.isEmpty()) {
            append(d, " " + detail, WorkshopStyle.text(), null);
        }
        if (suggestion != null) {
            final MouseAdapter link = new MouseAdapter() {
                // the position under the mouse is the nearer gap between letters, so a click on the right half of a
                // letter lands after it; a one-letter link needs the letter before the position checked too
                private boolean onLink(final MouseEvent e) {
                    final int at = pane.viewToModel2D(e.getPoint());
                    return isFix(at, e) || isFix(at - 1, e);
                }

                private boolean isFix(final int at, final MouseEvent e) {
                    if (at < 0 || at >= d.getLength() || d.getCharacterElement(at).getAttributes().getAttribute(FIX) == null) {
                        return false;
                    }
                    try {
                        final Rectangle2D from = pane.modelToView2D(at);
                        final Rectangle2D to = pane.modelToView2D(at + 1);
                        return e.getY() >= from.getY() && e.getY() < from.getMaxY()
                            && (to.getY() != from.getY() || e.getX() >= from.getX() && e.getX() < to.getX());
                    } catch (final BadLocationException ex) {
                        return false;
                    }
                }

                @Override
                public void mouseClicked(final MouseEvent e) {
                    if (onLink(e)) {
                        fix.run();
                    }
                }

                @Override
                public void mouseMoved(final MouseEvent e) {
                    pane.setCursor(Cursor.getPredefinedCursor(onLink(e) ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                }
            };
            pane.addMouseListener(link);
            pane.addMouseMotionListener(link);
        }
        return fit(pane, width);
    }

    /** The baseline of the pane's first line, from the tallest ascent and deepest descent of the fonts on it. */
    private static int firstBaseline(final JTextPane pane) {
        try {
            final Rectangle2D first = pane.modelToView2D(0);
            final int ascent = Math.max(pane.getFontMetrics(WorkshopStyle.body()).getAscent(),
                pane.getFontMetrics(WorkshopStyle.code()).getAscent());
            final int descent = Math.max(pane.getFontMetrics(WorkshopStyle.body()).getDescent(),
                pane.getFontMetrics(WorkshopStyle.code()).getDescent());
            // the line's box holds the line spacing around the text, so the text sits in its middle
            return (int) Math.round(first.getY() + (first.getHeight() - ascent - descent) / 2) + ascent;
        } catch (final BadLocationException e) {
            return 0;
        }
    }

    private static JTextPane wrapped(final String s, final Color color, final int width) {
        final JTextPane pane = textPane();
        append(pane.getStyledDocument(), s, color, null);
        return fit(pane, width);
    }

    private static JTextPane textPane() {
        final JTextPane pane = new JTextPane();
        pane.setFont(WorkshopStyle.body());
        pane.getDocument().putProperty("i18n", Boolean.TRUE);
        pane.setEditable(false);
        pane.setFocusable(false);
        pane.setOpaque(false);
        pane.setBorder(BorderFactory.createEmptyBorder());
        pane.setMargin(new Insets(0, 0, 0, 0));
        return pane;
    }

    /** Spaces the lines as the script does and fixes the pane's height to its text wrapped at this width. */
    private static JTextPane fit(final JTextPane pane, final int width) {
        final StyledDocument d = pane.getStyledDocument();
        final SimpleAttributeSet para = new SimpleAttributeSet();
        StyleConstants.setLineSpacing(para, WorkshopStyle.LINE_SPACING);
        d.setParagraphAttributes(0, d.getLength(), para, false);
        pane.setSize(width, Short.MAX_VALUE);
        pane.setPreferredSize(new Dimension(width, pane.getPreferredSize().height));
        return pane;
    }

    /** Marks the run of a suggestion that applies the fix when clicked. */
    private static final Object FIX = new Object();

    /** Appends text in the body font, with the linter's backtick spans in the script font; {@code link} is underlined. */
    private static void append(final StyledDocument d, final String s, final Color color, final String link) {
        final String[] parts = s.split("`", -1);
        for (int i = 0; i < parts.length; i++) {
            final boolean code = i % 2 == 1;
            final Font font = code ? WorkshopStyle.code() : WorkshopStyle.body();
            final SimpleAttributeSet a = new SimpleAttributeSet();
            StyleConstants.setFontFamily(a, font.getFamily());
            StyleConstants.setFontSize(a, WorkshopStyle.BODY);
            StyleConstants.setForeground(a, code ? WorkshopStyle.PARAM : color);
            if (code && parts[i].equals(link)) {
                StyleConstants.setUnderline(a, true);
                a.addAttribute(FIX, Boolean.TRUE);
            }
            try {
                d.insertString(d.getLength(), parts[i], a);
            } catch (final BadLocationException e) {
                return;
            }
        }
    }

    /** The finding's shape and word: a red circle and "Error", or an amber triangle and "Warning". */
    private static JLabel severity(final Severity s) {
        final boolean error = s == Severity.ERROR;
        final JLabel label = plain(msg(error ? "lblWorkshopError" : "lblWorkshopWarning"), error ? WorkshopStyle.ERROR : WorkshopStyle.WARNING);
        label.setIcon(new SeverityIcon(s, 9));
        label.setIconTextGap(6);
        return label;
    }

    private static JLabel plain(final String text, final Color color) {
        return WorkshopStyle.label(text, WorkshopStyle.body(), color);
    }

    private static String count(final String key, final long n) {
        return n == 1 ? msg(key + "One") : msg(key, n);
    }

    private static String msg(final String key, final Object... args) {
        return Localizer.getInstance().getMessage(key, args);
    }

    @Override
    public EDocID getDocumentID() {
        return EDocID.WORKSHOP_PROBLEMS;
    }

    @Override
    public DragTab getTabLabel() {
        return tab;
    }

    @Override
    public CCardProblems getLayoutControl() {
        return CCardProblems.SINGLETON_INSTANCE;
    }

    @Override
    public void setParentCell(final DragCell cell0) {
        parentCell = cell0;
    }

    @Override
    public DragCell getParentCell() {
        return parentCell;
    }

    @Override
    public void populate() {
        final JPanel body = parentCell.getBody();
        body.setLayout(new MigLayout("insets 1, gap 0, wrap"));
        body.add(scroll, "w 100%, h 100%");
    }
}

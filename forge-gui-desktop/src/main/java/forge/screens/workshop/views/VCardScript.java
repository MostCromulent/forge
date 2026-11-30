package forge.screens.workshop.views;

import java.awt.Color;
import java.awt.Graphics;
import java.awt.geom.Rectangle2D;
import java.awt.Insets;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.JPanel;
import javax.swing.JTextPane;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultStyledDocument;
import javax.swing.text.Element;
import javax.swing.text.Highlighter;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

import forge.gui.card.CardScriptLinter.Severity;
import forge.gui.card.CardScriptParser;
import forge.gui.framework.DragCell;
import forge.gui.framework.DragTab;
import forge.gui.framework.EDocID;
import forge.gui.framework.IVDoc;
import forge.localinstance.skin.FSkinProp;
import forge.screens.workshop.controllers.CCardScript;
import forge.screens.workshop.controllers.LintResult;
import forge.toolbox.FLabel;
import forge.toolbox.FScrollPane;
import forge.toolbox.FSkin;
import forge.toolbox.FTextPane;
import forge.util.Localizer;
import net.miginfocom.swing.MigLayout;

/** 
 * Assembles Swing components of workshop card script tab.
 *
 * <br><br><i>(V at beginning of class name denotes a view class.)</i>
 */
public enum VCardScript implements IVDoc<CCardScript> {
    /** */
    SINGLETON_INSTANCE;

    private static final Pattern LINE_PREFIX = Pattern.compile("^(SVar:[^:]+:|[A-Za-z]+:)");
    static final Pattern PARAM = Pattern.compile("\\b([A-Za-z][A-Za-z0-9]*)\\$");
    private static final Pattern DESCRIPTION = Pattern.compile("(?:Description|Desc)\\$\\s*([^|]*)");

    // Fields used with interface IVDoc
    private DragCell parentCell;
    private final DragTab tab = new DragTab(Localizer.getInstance().getMessage("lblCardScript"));

    private final FTextPane txtScript = new FTextPane() {
        @Override
        protected void paintComponent(final Graphics g) {
            paintCurrentLine(g);
            super.paintComponent(g);
        }
    };
    private final FScrollPane scrollScript;
    private final StyledDocument doc;
    private final ScriptGutter gutter;
    private final ParameterSection parameters = new ParameterSection();
    private final Map<Severity, Highlighter.HighlightPainter> painters = new EnumMap<>(Severity.class);
    private final Map<String, SimpleAttributeSet> styles = new HashMap<>();
    private final SimpleAttributeSet lineSpacing = new SimpleAttributeSet();

    private final FLabel btnSave = new FLabel.Builder().opaque().hoverable().fontSize(WorkshopStyle.BODY)
        .text(Localizer.getInstance().getMessage("lblSave")).icon(FSkin.getIcon(FSkinProp.ICO_SAVE)).enabled(false).build();
    private final FLabel btnNewCard = new FLabel.Builder().opaque().hoverable().fontSize(WorkshopStyle.BODY)
        .text(Localizer.getInstance().getMessage("lblWorkshopNew")).icon(FSkin.getIcon(FSkinProp.ICO_NEW)).build();
    private final FLabel btnTest = new FLabel.Builder().opaque().hoverable().fontSize(WorkshopStyle.BODY)
        .text(Localizer.getInstance().getMessage("lblWorkshopTest")).icon(FSkin.getIcon(FSkinProp.ICO_DOCK_MACRO_PLAY)).build();

    //========== Constructor
    VCardScript() {
        txtScript.setEditable(true);
        txtScript.setFocusable(true);
        txtScript.setFont(WorkshopStyle.code());
        doc = new DefaultStyledDocument();
        // lay text out with the same fractional glyph widths it is painted with, so coloured runs don't overlap
        doc.putProperty("i18n", Boolean.TRUE);
        txtScript.setDocument(doc);
        StyleConstants.setLineSpacing(lineSpacing, WorkshopStyle.LINE_SPACING);
        // a wrapped line continues indented, so it doesn't read as a new line without a number
        final float indent = 2 * txtScript.getFontMetrics(txtScript.getFont()).charWidth('m');
        StyleConstants.setLeftIndent(lineSpacing, indent);
        StyleConstants.setFirstLineIndent(lineSpacing, -indent);
        txtScript.setMargin(new Insets(6, 4, 6, 4));
        scrollScript = new FScrollPane(txtScript, true);
        gutter = new ScriptGutter(txtScript, WorkshopStyle.muted());
        scrollScript.setRowHeaderView(gutter);
        scrollScript.getRowHeader().setOpaque(false);
        painters.put(Severity.ERROR, new SquigglePainter(WorkshopStyle.ERROR, true));
        painters.put(Severity.WARN, new SquigglePainter(WorkshopStyle.WARNING, false));
        styles.put("plain", color(FSkin.getColor(FSkin.Colors.CLR_TEXT).getColor()));
        styles.put("key", color(WorkshopStyle.KEY));
        styles.put("param", color(WorkshopStyle.PARAM));
        styles.put("value", color(WorkshopStyle.TEXT_VALUE));
    }

    /** Every run sets the script font itself, since the document doesn't take the pane's font. */
    private static SimpleAttributeSet color(final Color c) {
        final SimpleAttributeSet set = new SimpleAttributeSet();
        StyleConstants.setForeground(set, c);
        StyleConstants.setFontFamily(set, WorkshopStyle.codeFamily());
        StyleConstants.setFontSize(set, WorkshopStyle.BODY);
        return set;
    }

    public JTextPane getTxtScript() {
        return txtScript;
    }

    public FLabel getBtnSave() {
        return btnSave;
    }

    public FLabel getBtnNewCard() {
        return btnNewCard;
    }

    public FLabel getBtnTest() {
        return btnTest;
    }

    public ParameterSection getParameters() {
        return parameters;
    }

    /** Shades the caret's line, wrapped continuation included, across the pane's width. */
    private void paintCurrentLine(final Graphics g) {
        final Element root = doc.getDefaultRootElement();
        final Element line = root.getElement(root.getElementIndex(txtScript.getCaretPosition()));
        try {
            final Rectangle2D top = txtScript.modelToView2D(line.getStartOffset());
            final Rectangle2D bottom = txtScript.modelToView2D(Math.max(line.getStartOffset(), line.getEndOffset() - 1));
            if (top == null || bottom == null) {
                return;
            }
            g.setColor(WorkshopStyle.CURRENT_LINE);
            g.fillRect(0, (int) top.getY(), txtScript.getWidth(), (int) (bottom.getMaxY() - top.getY()));
        } catch (final BadLocationException e) {
            // the caret is past the text while it changes
        }
    }

    public void showCurrentLine() {
        txtScript.repaint();
    }

    /** Underlines each finding, marks its line in the gutter, and recolours the script. */
    public void showLint(final LintResult result) {
        final Highlighter highlighter = txtScript.getHighlighter();
        for (final Highlighter.Highlight h : highlighter.getHighlights()) {
            if (h.getPainter() instanceof SquigglePainter) {
                highlighter.removeHighlight(h);
            }
        }
        final Map<Integer, Severity> marks = new HashMap<>();
        final List<CardScriptParser.Region> regions = CardScriptParser.regions(result.text(), result.findings());
        for (final CardScriptParser.Region r : regions) {
            final Severity s = r.finding().severity();
            marks.merge(r.finding().line(), s, (a, b) -> a == Severity.ERROR ? a : b);
            try {
                highlighter.addHighlight(r.offset(), r.offset() + Math.max(1, r.length()), painters.get(s));
            } catch (final BadLocationException e) {
                // the text changed since this lint; the next one replaces it
            }
        }
        gutter.setMarks(marks);
        colorize(result.text());
    }

    private void colorize(final String text) {
        doc.setParagraphAttributes(0, doc.getLength(), lineSpacing, false);
        doc.setCharacterAttributes(0, doc.getLength(), styles.get("plain"), true);
        int start = 0;
        for (final String line : text.split("\n", -1)) {
            final Matcher prefix = LINE_PREFIX.matcher(line);
            if (prefix.find()) {
                doc.setCharacterAttributes(start, prefix.end(), styles.get("key"), true);
            }
            final Matcher param = PARAM.matcher(line);
            while (param.find()) {
                doc.setCharacterAttributes(start + param.start(1), param.end() - param.start(1), styles.get("param"), true);
            }
            final Matcher desc = DESCRIPTION.matcher(line);
            while (desc.find()) {
                doc.setCharacterAttributes(start + desc.start(1), desc.end(1) - desc.start(1), styles.get("value"), true);
            }
            start += line.length() + 1;
        }
    }

    //========== Overridden methods

    /* (non-Javadoc)
     * @see forge.gui.framework.IVDoc#getDocumentID()
     */
    @Override
    public EDocID getDocumentID() {
        return EDocID.WORKSHOP_CARDSCRIPT;
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.IVDoc#getTabLabel()
     */
    @Override
    public DragTab getTabLabel() {
        return tab;
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.IVDoc#getLayoutControl()
     */
    @Override
    public CCardScript getLayoutControl() {
        return CCardScript.SINGLETON_INSTANCE;
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.IVDoc#setParentCell(forge.gui.framework.DragCell)
     */
    @Override
    public void setParentCell(final DragCell cell0) {
        this.parentCell = cell0;
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.IVDoc#getParentCell()
     */
    @Override
    public DragCell getParentCell() {
        return this.parentCell;
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.IVDoc#populate()
     */
    @Override
    public void populate() {
        final JPanel body = parentCell.getBody();
        body.setLayout(new MigLayout("insets 1, gap 0, wrap"));
        final JPanel toolbar = new JPanel(new MigLayout("insets 4 6 4 6, gap 6"));
        toolbar.setOpaque(false);
        toolbar.add(btnSave, "w 84!, h 26!");
        toolbar.add(btnNewCard, "w 84!, h 26!");
        toolbar.add(btnTest, "w 84!, h 26!");
        body.add(toolbar, "w 100%");
        body.add(scrollScript, "w 100%, h 100%, pushy");
        // a fixed share, so the script doesn't jump as the caret moves on and off ability lines
        body.add(new FScrollPane(parameters, false), "w 100%, h 30%!");
    }
}

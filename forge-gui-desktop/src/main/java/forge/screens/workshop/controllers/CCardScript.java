package forge.screens.workshop.controllers;

import java.awt.Cursor;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.swing.AbstractAction;
import javax.swing.JTextPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.AbstractDocument;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.Element;
import javax.swing.undo.UndoManager;

import com.google.common.collect.ImmutableList;

import forge.Singletons;
import forge.card.CardDb;
import forge.card.CardEdition;
import forge.card.CardRarity;
import forge.card.CardRules;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.gui.UiCommand;
import forge.gui.card.CardScriptInfo;
import forge.gui.card.CardScriptLinter;
import forge.gui.framework.FScreen;
import forge.gui.framework.ICDoc;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.screens.workshop.WorkshopLint;
import forge.screens.workshop.WorkshopTest;
import forge.screens.workshop.menus.WorkshopFileMenu;
import forge.screens.workshop.views.VCardScript;
import forge.screens.workshop.views.VWorkshopCatalog;
import forge.toolbox.FOptionPane;
import forge.util.Localizer;
import forge.util.TextUtil;

/**
 * Controls the "card script" panel in the workshop UI.
 *
 * <br><br><i>(C at beginning of class name denotes a control class.)</i>
 *
 */
public enum CCardScript implements ICDoc {
    SINGLETON_INSTANCE;

    private static final String NEW_CARD_TEMPLATE = "Name:New Card\nManaCost:\nTypes:\nOracle:\n";
    private static final Pattern ABILITY = Pattern.compile("^(?:A:|SVar:[^:]+:)\\s*(SP|AB|DB)\\$\\s*([A-Za-z]+)");

    private PaperCard currentCard;
    private CardScriptInfo currentScriptInfo;
    private boolean isTextDirty;
    private boolean switchInProgress;
    private boolean refreshing;

    private final Timer lintTimer = new Timer(300, e -> lint());
    private final ExecutorService linting = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Workshop lint");
        t.setDaemon(true);
        return t;
    });
    private final List<Consumer<LintResult>> lintListeners = new ArrayList<>();
    private LintResult lastLint;

    CCardScript() {
        lintTimer.setRepeats(false);
        final VCardScript view = VCardScript.SINGLETON_INSTANCE;
        view.getTxtScript().getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void removeUpdate(final DocumentEvent arg0) {
                updateDirtyFlag();
                lintTimer.restart();
            }
            @Override
            public void insertUpdate(final DocumentEvent arg0) {
                updateDirtyFlag();
                lintTimer.restart();
            }
            @Override
            public void changedUpdate(final DocumentEvent arg0) {
                // style changes from the colouring; the text is the same
            }
        });
        view.getTxtScript().addCaretListener(e -> {
            view.showCurrentLine();
            showParameters();
        });
        view.getParameters().setOnPick(this::appendParam);
        view.getParameters().setRefresh(this::showParameters);
        view.getBtnSave().setCommand((UiCommand) this::saveChanges);
        view.getBtnNewCard().setCommand((UiCommand) this::newCard);
        view.getBtnTest().setCommand((UiCommand) this::testCard);
        new ScriptCompletion(view.getTxtScript(), this::currentAbility);
        installSVarNavigation(view.getTxtScript());
        installUndo(view.getTxtScript());
    }

    /** Ctrl+Z and Ctrl+Y for typing and fixes; the colouring's style changes aren't edits. */
    private void installUndo(final JTextPane pane) {
        pane.getDocument().addUndoableEditListener(e -> {
            if (!(e.getEdit() instanceof AbstractDocument.DefaultDocumentEvent d) || d.getType() != DocumentEvent.EventType.CHANGE) {
                undo.addEdit(e.getEdit());
            }
        });
        final int menu = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        pane.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, menu), "workshopUndo");
        pane.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_Y, menu), "workshopRedo");
        pane.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, menu | InputEvent.SHIFT_DOWN_MASK), "workshopRedo");
        pane.getActionMap().put("workshopUndo", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (undo.canUndo() && pane.isEditable()) {
                    undo.undo();
                }
            }
        });
        pane.getActionMap().put("workshopRedo", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (undo.canRedo() && pane.isEditable()) {
                    undo.redo();
                }
            }
        });
    }

    private void updateDirtyFlag() {
        final boolean isTextNowDirty = !refreshing && currentScriptInfo != null
            && (currentScriptInfo.isNew() || !VCardScript.SINGLETON_INSTANCE.getTxtScript().getText().equals(currentScriptInfo.getText()));
        if (isTextDirty == isTextNowDirty) { return; }
        isTextDirty = isTextNowDirty;
        VCardScript.SINGLETON_INSTANCE.getBtnSave().setEnabled(isTextNowDirty);
        VCardScript.SINGLETON_INSTANCE.getTabLabel().setText((isTextNowDirty ? "*" : "") + Localizer.getInstance().getMessage("lblCardScript"));
        WorkshopFileMenu.updateSaveEnabled();
    }

    public void addLintListener(final Consumer<LintResult> listener) {
        lintListeners.add(listener);
        if (lastLint != null) {
            listener.accept(lastLint);
        }
    }

    private void lint() {
        final String text = VCardScript.SINGLETON_INSTANCE.getTxtScript().getText();
        final boolean isNew = isEditingNewCard();
        linting.execute(() -> {
            final boolean scanned = WorkshopLint.isScanned();
            final List<CardScriptLinter.Finding> findings = new ArrayList<>();
            if (!text.isBlank()) {
                findings.addAll(new CardScriptLinter(WorkshopLint.params()).lint(text));
            }
            final String name = scriptName(text);
            if (isNew && name != null && isNameTaken(name)) {
                // only Save would refuse it otherwise
                findings.add(new CardScriptLinter.Finding(nameLine(text), CardScriptLinter.Severity.ERROR, "NAME-TAKEN",
                    "a card named `" + name + "` already exists", name, null));
            }
            SwingUtilities.invokeLater(() -> {
                if (!text.equals(VCardScript.SINGLETON_INSTANCE.getTxtScript().getText())) {
                    return; // a newer lint is on its way
                }
                lastLint = new LintResult(text, findings, scanned);
                VCardScript.SINGLETON_INSTANCE.showLint(lastLint);
                lintListeners.forEach(l -> l.accept(lastLint));
                showParameters();
                showPreview(text);
            });
        });
    }

    /** Shows the script as it stands in Card Detail and Card Picture, before it is saved. */
    private void showPreview(final String text) {
        final PaperCard preview;
        try {
            final CardRules rules = CardRules.fromScript(scriptLines(text));
            // Card Detail can't show a card without a type line yet
            if (rules.getName() == null || rules.getName().isBlank() || rules.getType() == null) {
                return;
            }
            preview = currentCard != null && currentCard.getName().equals(rules.getName())
                ? new PaperCard(rules, currentCard.getEdition(), currentCard.getRarity())
                : new PaperCard(rules, CardEdition.UNKNOWN_CODE, CardRarity.Unknown);
        } catch (final RuntimeException e) {
            return; // not a card yet; keep the last preview
        }
        // the UI caches one Card per printing, so replace it with this version of the script
        Card.updateCard(preview);
        VWorkshopCatalog.SINGLETON_INSTANCE.getCDetailPicture().showItem(preview);
    }

    /** The name on the script's Name line, or null if it has none. */
    private static String scriptName(final String text) {
        for (final String line : text.split("\n")) {
            if (line.startsWith("Name:") && !line.substring(5).isBlank()) {
                return line.substring(5).trim();
            }
        }
        return null;
    }

    private static int nameLine(final String text) {
        final String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("Name:")) {
                return i + 1;
            }
        }
        return 1;
    }

    /** A name in the card database, unless the Workshop renamed that card away. */
    private static boolean isNameTaken(final String name) {
        return (FModel.getMagicDb().getCommonCards().getCard(name) != null || FModel.getMagicDb().getVariantCards().getCard(name) != null)
            && !VWorkshopCatalog.SINGLETON_INSTANCE.isRenamedAway(name);
    }

    /** The script's lines without blank ones, which the card reader can't take. */
    private static List<String> scriptLines(final String text) {
        return Arrays.stream(text.split("\n")).filter(l -> !l.isBlank()).collect(Collectors.toList());
    }

    private void showParameters() {
        final int line = caretLine();
        final String text = lineText(line);
        final Matcher m = ABILITY.matcher(text);
        final Optional<ApiType> api = m.find() ? apiOf(m) : Optional.empty();
        if (api.isEmpty()) {
            final boolean other = text.startsWith("T:") || text.startsWith("R:") || text.startsWith("S:");
            VCardScript.SINGLETON_INSTANCE.getParameters().showIdle(other ? "lblWorkshopParamsNoHelp" : "lblWorkshopParamsIdle");
            return;
        }
        final String kind = switch (m.group(1)) {
            case "SP" -> "lblWorkshopSpell";
            case "AB" -> "lblWorkshopAbility";
            default -> "lblWorkshopSubAbility";
        };
        VCardScript.SINGLETON_INSTANCE.getParameters().show(line, api.get(), Localizer.getInstance().getMessage(kind),
            text, WorkshopLint.params());
    }

    /** The API named by SP$, AB$ or DB$ on the caret's line. */
    public Optional<ApiType> currentAbility() {
        final Matcher m = ABILITY.matcher(lineText(caretLine()));
        return m.find() ? apiOf(m) : Optional.empty();
    }

    private static Optional<ApiType> apiOf(final Matcher m) {
        try {
            return Optional.of(ApiType.smartValueOf(m.group(2)));
        } catch (final RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Element lineElement(final int line) {
        final Element root = VCardScript.SINGLETON_INSTANCE.getTxtScript().getDocument().getDefaultRootElement();
        return line >= 1 && line <= root.getElementCount() ? root.getElement(line - 1) : null;
    }

    private static int caretLine() {
        final JTextPane pane = VCardScript.SINGLETON_INSTANCE.getTxtScript();
        return pane.getDocument().getDefaultRootElement().getElementIndex(pane.getCaretPosition()) + 1;
    }

    private static String lineText(final int line) {
        final Element e = lineElement(line);
        if (e == null) {
            return "";
        }
        try {
            return e.getDocument().getText(e.getStartOffset(), e.getEndOffset() - e.getStartOffset()).replace("\n", "");
        } catch (final BadLocationException ex) {
            return "";
        }
    }

    public void goToLine(final int line) {
        final Element e = lineElement(line);
        if (e == null) {
            return;
        }
        final JTextPane pane = VCardScript.SINGLETON_INSTANCE.getTxtScript();
        pane.requestFocusInWindow();
        pane.setCaretPosition(e.getStartOffset());
    }

    /**
     * Replaces the first {@code from} on this line, as a finding's fix does. A word must start a word, so a fix to
     * {@code Tgts$} leaves {@code ValidTgts$} alone.
     */
    public void replaceInLine(final int line, final String from, final String to) {
        final Element e = lineElement(line);
        final String text = lineText(line);
        int at = text.indexOf(from);
        if (!from.isEmpty() && Character.isLetterOrDigit(from.charAt(0))) {
            while (at > 0 && Character.isLetterOrDigit(text.charAt(at - 1))) {
                at = text.indexOf(from, at + 1);
            }
        }
        if (e == null || at < 0 || !VCardScript.SINGLETON_INSTANCE.getTxtScript().isEditable()) {
            return;
        }
        final Document d = e.getDocument();
        try {
            d.remove(e.getStartOffset() + at, from.length());
            d.insertString(e.getStartOffset() + at, to, null);
        } catch (final BadLocationException ex) {
            return;
        }
        goToLine(line);
    }

    /** Adds {@code | Name$ } to the end of the caret's line and puts the caret after it. */
    public void appendParam(final String name) {
        final JTextPane pane = VCardScript.SINGLETON_INSTANCE.getTxtScript();
        final int line = caretLine();
        final Element e = lineElement(line);
        if (!pane.isEditable() || e == null) {
            return;
        }
        final int end = e.getEndOffset() - 1;
        final String insert = (lineText(line).endsWith(" ") ? "" : " ") + "| " + name + "$ ";
        try {
            e.getDocument().insertString(end, insert, null);
        } catch (final BadLocationException ex) {
            return;
        }
        pane.requestFocusInWindow();
        pane.setCaretPosition(end + insert.length());
    }

    public PaperCard getCurrentCard() {
        return currentCard;
    }

    public void showCard(final PaperCard card) {
        if (currentCard == card || switchInProgress) { return; }

        if (!canSwitchAway(true)) { //ensure current card saved before changing to a different card
            VWorkshopCatalog.SINGLETON_INSTANCE.getCardManager().setSelectedItem(currentCard); //return selection to current card //TODO: fix so clicking away again doesn't cause weird selection problems
            return;
        }

        openCard(card);
    }

    /** Opens a card, or clears the editor for null, without asking about unsaved changes: the caller has asked. */
    public void openCard(final PaperCard card) {
        currentCard = card;
        currentScriptInfo = card != null ? CardScriptInfo.getScriptFor(card.getRules()) : null;
        back.clear();
        refresh();
        WorkshopLint.start(this::lint);
    }

    /** True while the editor holds a new card that hasn't been saved yet. */
    public boolean isEditingNewCard() {
        return currentScriptInfo != null && currentScriptInfo.isNew();
    }

    /** Plays the card, as written, in the Workshop's test game; unsaved changes are saved first. */
    private void testCard() {
        if (hasChanges() && (!FOptionPane.showConfirmDialog(Localizer.getInstance().getMessage("lblWorkshopSaveBeforeTest"),
                Localizer.getInstance().getMessage("lblWorkshopTest")) || !saveChanges())) {
            return;
        }
        if (currentCard == null) {
            FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopTestNeedsSave"));
            return;
        }
        if (currentCard.getRules().isVariant()) {
            // the test scenario only finds cards in the common card database
            FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopTestVariant"));
            return;
        }
        WorkshopTest.start(currentCard);
    }

    /** Caret positions before each SVar jump, newest first, for Alt+Left. */
    private final Deque<Integer> back = new ArrayDeque<>();
    private final UndoManager undo = new UndoManager();

    /**
     * Ctrl+click on a word naming one of the script's SVars jumps to its SVar line; on the SVar line's own name, to the
     * first line that refers to it. Alt+Left returns. Ctrl over such a word shows the hand cursor.
     */
    private void installSVarNavigation(final JTextPane pane) {
        pane.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                if (!e.isControlDown() && !e.isMetaDown()) {
                    return;
                }
                final int target = svarTarget(pane, pane.viewToModel2D(e.getPoint()));
                if (target >= 0) {
                    back.push(pane.getCaretPosition());
                    pane.setCaretPosition(target);
                    pane.requestFocusInWindow();
                }
            }
        });
        pane.addMouseMotionListener(new MouseAdapter() {
            @Override
            public void mouseMoved(final MouseEvent e) {
                final boolean link = (e.isControlDown() || e.isMetaDown()) && svarTarget(pane, pane.viewToModel2D(e.getPoint())) >= 0;
                pane.setCursor(Cursor.getPredefinedCursor(link ? Cursor.HAND_CURSOR : Cursor.TEXT_CURSOR));
            }
        });
        pane.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, InputEvent.ALT_DOWN_MASK), "workshopBack");
        pane.getActionMap().put("workshopBack", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (!back.isEmpty()) {
                    pane.setCaretPosition(Math.min(back.pop(), pane.getDocument().getLength()));
                }
            }
        });
    }

    /** Where Ctrl+click at this offset goes: the SVar a word names, or its first use from its own name; else -1. */
    private static int svarTarget(final JTextPane pane, final int offset) {
        final String text = pane.getText().replace("\r\n", "\n");
        if (offset < 0 || offset >= text.length()) {
            return -1;
        }
        int start = offset, end = offset;
        while (start > 0 && isWordChar(text.charAt(start - 1))) {
            start--;
        }
        while (end < text.length() && isWordChar(text.charAt(end))) {
            end++;
        }
        if (start == end) {
            return -1;
        }
        final String word = text.substring(start, end);
        final int lineStart = text.lastIndexOf('\n', start - 1) + 1;
        final String definition = "SVar:" + word + ":";
        final boolean onDefinition = text.startsWith(definition, lineStart) && start == lineStart + 5;
        final Pattern use = Pattern.compile("\\b" + Pattern.quote(word) + "\\b");
        int at = 0;
        for (final String line : text.split("\n", -1)) {
            if (onDefinition ? at != lineStart && use.matcher(line).find() : line.startsWith(definition)) {
                return at;
            }
            at += line.length() + 1;
        }
        return -1;
    }

    private static boolean isWordChar(final char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /** Opens an unsaved script from a template; Save writes it to the selected folder. */
    public void newCard() {
        if (!canSwitchAway(true)) {
            return;
        }
        currentCard = null;
        currentScriptInfo = CardScriptInfo.newCard(NEW_CARD_TEMPLATE);
        refresh();
        updateDirtyFlag();
        WorkshopLint.start(this::lint);
    }

    public void refresh() {
        if (refreshing) { return; }
        refreshing = true;
        try {
            refreshScript();
        } finally {
            refreshing = false;
        }
        lintTimer.restart();
    }

    private void refreshScript() {
        final JTextPane txtScript = VCardScript.SINGLETON_INSTANCE.getTxtScript();
        txtScript.setText(currentScriptInfo != null ? currentScriptInfo.getText() : "");
        txtScript.setEditable(currentScriptInfo != null && (currentScriptInfo.canEdit() || currentScriptInfo.isNew()));
        txtScript.setCaretPosition(0); //keep scrolled to top
        undo.discardAllEdits();
    }

    /** A script under cardsfolder, which ships with Forge. */
    private static boolean isShipped(final File file) {
        return file.toPath().toAbsolutePath().normalize().startsWith(Path.of(ForgeConstants.CARD_DATA_DIR).toAbsolutePath().normalize());
    }

    public boolean hasChanges() {
        return currentScriptInfo != null && isTextDirty;
    }

    private static final ImmutableList<String> switchAwayOptions = ImmutableList.of(
        Localizer.getInstance().getMessage("lblSave"),
        Localizer.getInstance().getMessage("lblDontSave"),
        Localizer.getInstance().getMessage("lblCancel")
    );
    public boolean canSwitchAway(final boolean isCardChanging) {
        if (switchInProgress) { return false; }
        if (!hasChanges()) { return true; }

        switchInProgress = true;
        Singletons.getControl().ensureScreenActive(FScreen.WORKSHOP_SCREEN); //ensure Workshop is active before showing dialog
        final int choice = FOptionPane.showOptionDialog(
                Localizer.getInstance().getMessage("lblSaveChangesToDestConfirm", currentCard != null ? currentCard.toString()
                    : Objects.requireNonNullElse(scriptName(VCardScript.SINGLETON_INSTANCE.getTxtScript().getText()),
                        Localizer.getInstance().getMessage("lblWorkshopNewCard"))),
                Localizer.getInstance().getMessage("lblSaveChangesConfirm"),
                FOptionPane.QUESTION_ICON,
                switchAwayOptions);
        switchInProgress = false;

        if (choice == -1 || choice == 2) { return false; }

        if (choice == 0 && !saveChanges()) { return false; }

        if (!isCardChanging) {
            refresh(); //refresh if current card isn't changing to restore script text from file
        }
        return true;
    }

    public boolean saveChanges() {
        if (!hasChanges()) { return true; } //not need if text hasn't been changed

        final String text = VCardScript.SINGLETON_INSTANCE.getTxtScript().getText();
        if (scriptName(text) == null) {
            FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopNoName"));
            return false;
        }
        if (!currentScriptInfo.isNew() && isShipped(currentScriptInfo.getFile())
                && !FOptionPane.showConfirmDialog(Localizer.getInstance().getMessage("lblWorkshopSaveShipped"),
                    Localizer.getInstance().getMessage("lblSave"))) {
            return false;
        }
        final CardRules newRules;
        try {
            newRules = CardRules.fromScript(scriptLines(text));
        } catch (final RuntimeException e) {
            FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopParseError",
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return false;
        }
        final long errors = lastLint == null || !lastLint.text().equals(text) ? 0
            : lastLint.findings().stream().filter(f -> f.severity() == CardScriptLinter.Severity.ERROR).count();
        if (errors > 0 && !FOptionPane.showConfirmDialog(Localizer.getInstance().getMessage("lblWorkshopSaveWithErrors", errors),
                Localizer.getInstance().getMessage("lblSave"))) {
            return false;
        }
        final CardDb cardDb = newRules.isVariant() ? FModel.getMagicDb().getVariantCards() :
            FModel.getMagicDb().getCommonCards();

        if (currentScriptInfo.isNew()) {
            if (newRules.getName() == null || newRules.getName().isBlank()) {
                FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopNoName"));
                return false;
            }
            if (isNameTaken(newRules.getName())) {
                FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopNameTaken", newRules.getName()));
                return false;
            }
            final File dir = CWorkshopFolders.SINGLETON_INSTANCE.newCardDir();
            if (!currentScriptInfo.saveAs(dir, newRules.getName(), text)) {
                FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopSaveFailed", newRules.getName()));
                return false;
            }
        } else if (!currentScriptInfo.trySetText(text)) {
            return false;
        }

        updateDirtyFlag();

        final String oldName = currentCard != null ? currentCard.getName() : null;
        if (oldName != null && !oldName.equals(newRules.getName())) {
            // the file follows the name, so the old name's file is free for a new card; kept if the name's is taken
            currentScriptInfo.moveTo(new File(currentScriptInfo.getFile().getParentFile(),
                CardScriptInfo.fileNameFor(TextUtil.normalizeText(newRules.getName()))));
        }
        // the folder tree places a card by the file it came from
        newRules.setPath(currentScriptInfo.getFile().getPath());
        cardDb.getEditor().putCard(newRules);
        // putCard keeps the stored rules of a name already in the database, with their old file
        cardDb.getCard(newRules.getName()).getRules().setPath(newRules.getPath());
        if (newRules.getName().equals(oldName)) {
            Card.updateCard(currentCard);
        } else {
            VWorkshopCatalog.SINGLETON_INSTANCE.renamed(oldName, newRules.getName());
            currentCard = cardDb.getCard(newRules.getName());
            CWorkshopFolders.SINGLETON_INSTANCE.refresh();
            if (currentCard != null) {
                VWorkshopCatalog.SINGLETON_INSTANCE.getCardManager().setSelectedItem(currentCard);
            }
        }

        VWorkshopCatalog.SINGLETON_INSTANCE.getCardManager().repaint();
        VWorkshopCatalog.SINGLETON_INSTANCE.getCDetailPicture().showItem(currentCard);
        refresh();
        return true;
    }

    //========== Overridden methods

    @Override
    public void register() {
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.ICDoc#initialize()
     */
    @Override
    public void initialize() {
    }

    /* (non-Javadoc)
     * @see forge.gui.framework.ICDoc#update()
     */
    @Override
    public void update() {
    }
}

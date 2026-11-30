package forge.screens.workshop.controllers;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.JTextPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.Element;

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
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.screens.workshop.WorkshopLint;
import forge.screens.workshop.menus.WorkshopFileMenu;
import forge.screens.workshop.views.VCardScript;
import forge.screens.workshop.views.VWorkshopCatalog;
import forge.toolbox.FOptionPane;
import forge.util.Localizer;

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
        view.getCbNewCardLocation().setSelectedIndex(isCustomLocation() ? 1 : 0);
        view.getCbNewCardLocation().addActionListener(e -> {
            FModel.getPreferences().setPref(FPref.WORKSHOP_NEW_CARD_LOCATION,
                view.getCbNewCardLocation().getSelectedIndex() == 1 ? "custom" : "upcoming");
            FModel.getPreferences().save();
        });
        new ScriptCompletion(view.getTxtScript(), this::currentAbility);
    }

    private static boolean isCustomLocation() {
        return "custom".equals(FModel.getPreferences().getPref(FPref.WORKSHOP_NEW_CARD_LOCATION));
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
        linting.execute(() -> {
            final boolean scanned = WorkshopLint.isScanned();
            final List<CardScriptLinter.Finding> findings = text.isBlank() ? List.of()
                : new CardScriptLinter(WorkshopLint.params()).lint(text);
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
            final CardRules rules = CardRules.fromScript(Arrays.asList(text.split("\n")));
            if (rules.getName() == null || rules.getName().isBlank()) {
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

    private void showParameters() {
        final int line = caretLine();
        final String text = lineText(line);
        final Matcher m = ABILITY.matcher(text);
        final Optional<ApiType> api = currentAbility();
        if (!m.find() || api.isEmpty()) {
            VCardScript.SINGLETON_INSTANCE.getParameters().showIdle();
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
        if (!m.find()) {
            return Optional.empty();
        }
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

    /** Replaces the first {@code from} on this line, as a finding's fix does. */
    public void replaceInLine(final int line, final String from, final String to) {
        final Element e = lineElement(line);
        final int at = lineText(line).indexOf(from);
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

        currentCard = card;
        currentScriptInfo = card != null ? CardScriptInfo.getScriptFor(currentCard.getRules().getNormalizedName()) : null;
        refresh();
        WorkshopLint.start(this::lint);
    }

    /** Opens an unsaved script from a template; Save writes it to the chosen folder. */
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
                Localizer.getInstance().getMessage("lblSaveChangesToDestConfirm",
                    currentCard != null ? currentCard.toString() : Localizer.getInstance().getMessage("lblWorkshopNewCard")),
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
        final CardRules newRules;
        try {
            newRules = CardRules.fromScript(Arrays.asList(text.split("\n")));
        } catch (final RuntimeException e) {
            FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopNoName"));
            return false;
        }
        final CardDb cardDb = newRules.isVariant() ? FModel.getMagicDb().getVariantCards() :
            FModel.getMagicDb().getCommonCards();

        if (currentScriptInfo.isNew()) {
            if (newRules.getName() == null || newRules.getName().isBlank()) {
                FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopNoName"));
                return false;
            }
            if (cardDb.getCard(newRules.getName()) != null) {
                FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopNameTaken", newRules.getName()));
                return false;
            }
            final File dir = new File(isCustomLocation() ? ForgeConstants.USER_CUSTOM_CARDS_DIR
                : ForgeConstants.CARD_DATA_DIR + "upcoming");
            if (!currentScriptInfo.saveAs(dir, newRules.getName(), text)) {
                FOptionPane.showErrorDialog(Localizer.getInstance().getMessage("lblWorkshopSaveFailed", newRules.getName()));
                return false;
            }
        } else if (!currentScriptInfo.trySetText(text)) {
            return false;
        }

        updateDirtyFlag();

        final String oldName = currentCard != null ? currentCard.getName() : null;
        cardDb.getEditor().putCard(newRules);
        if (newRules.getName().equals(oldName)) {
            Card.updateCard(currentCard);
        } else {
            currentCard = cardDb.getCard(newRules.getName());
            if (currentCard != null) {
                VWorkshopCatalog.SINGLETON_INSTANCE.getCardManager().addItem(currentCard, 1);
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

    @Override
    public void initialize() {
    }

    @Override
    public void update() {
    }
}

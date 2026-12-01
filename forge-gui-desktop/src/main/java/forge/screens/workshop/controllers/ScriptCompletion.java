package forge.screens.workshop.controllers;

import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.JList;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.JTextComponent;

import forge.game.ability.ApiType;
import forge.gui.card.CardScriptParams;
import forge.screens.workshop.WorkshopLint;

/** Offers the params the caret line's effect accepts after {@code | }, and inserts the chosen one. */
final class ScriptCompletion {

    private static final Pattern PARTIAL = Pattern.compile("\\|\\s*([A-Za-z]*)$");
    private static final int MAX_ROWS = 8;

    private final JTextComponent text;
    private final Supplier<Optional<ApiType>> ability;
    private final JPopupMenu popup = new JPopupMenu();
    private final JList<String> list = new JList<>();
    private int partialStart = -1;
    private boolean navigated;

    ScriptCompletion(final JTextComponent text, final Supplier<Optional<ApiType>> ability) {
        this.text = text;
        this.ability = ability;
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setFont(text.getFont());
        list.setFocusable(false);
        popup.setFocusable(false);
        popup.add(new JScrollPane(list));
        text.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                SwingUtilities.invokeLater(ScriptCompletion.this::update);
            }
            @Override
            public void removeUpdate(final DocumentEvent e) {
                SwingUtilities.invokeLater(ScriptCompletion.this::update);
            }
            @Override
            public void changedUpdate(final DocumentEvent e) { }
        });
        text.addCaretListener(e -> {
            if (popup.isVisible() && text.getCaretPosition() < partialStart) {
                popup.setVisible(false);
            }
        });
        bind("UP", "completionUp", () -> move(-1));
        bind("DOWN", "completionDown", () -> move(1));
        bind("ENTER", "completionInsertEnter", () -> {
            // the list opens unasked, so Enter is a new line until the user picks from it
            if (navigated) {
                insert();
            } else {
                popup.setVisible(false);
                text.replaceSelection("\n");
            }
        });
        bind("TAB", "completionInsertTab", this::insert);
        bind("ESCAPE", "completionClose", () -> popup.setVisible(false));
    }

    /** Takes the key only while the popup shows; otherwise the text pane's own action runs. */
    private void bind(final String key, final String name, final Runnable action) {
        final KeyStroke stroke = KeyStroke.getKeyStroke(key);
        final Object previousKey = text.getInputMap().get(stroke);
        final Action previous = previousKey != null ? text.getActionMap().get(previousKey) : null;
        text.getInputMap().put(stroke, name);
        text.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (popup.isVisible()) {
                    action.run();
                } else if (previous != null) {
                    previous.actionPerformed(e);
                } else if (stroke.getKeyCode() == KeyEvent.VK_TAB) {
                    text.replaceSelection("\t");
                }
            }
        });
    }

    private void update() {
        if (!text.isEditable() || !text.hasFocus()) {
            popup.setVisible(false);
            return;
        }
        final int caret = text.getCaretPosition();
        final String before;
        try {
            final int lineStart = text.getDocument().getDefaultRootElement()
                .getElement(text.getDocument().getDefaultRootElement().getElementIndex(caret)).getStartOffset();
            before = text.getDocument().getText(lineStart, caret - lineStart);
        } catch (final BadLocationException e) {
            popup.setVisible(false);
            return;
        }
        final Matcher m = PARTIAL.matcher(before);
        final Optional<ApiType> api = ability.get();
        if (!m.find() || api.isEmpty()) {
            popup.setVisible(false);
            return;
        }
        final String partial = m.group(1).toLowerCase(Locale.ROOT);
        final List<String> matches = new ArrayList<>();
        for (final String p : candidates(api.get())) {
            if (p.toLowerCase(Locale.ROOT).startsWith(partial) && !p.equalsIgnoreCase(partial)) {
                matches.add(p + "$");
            }
        }
        if (matches.isEmpty()) {
            popup.setVisible(false);
            return;
        }
        if (partialStart != caret - m.group(1).length()) {
            navigated = false;
        }
        partialStart = caret - m.group(1).length();
        list.setListData(matches.toArray(new String[0]));
        list.setVisibleRowCount(Math.min(MAX_ROWS, matches.size()));
        list.setSelectedIndex(0);
        try {
            final Rectangle2D r = text.modelToView2D(partialStart);
            final Rectangle at = r.getBounds();
            popup.pack();
            popup.show(text, at.x, at.y + at.height);
            text.requestFocusInWindow();
        } catch (final BadLocationException e) {
            popup.setVisible(false);
        }
    }

    /**
     * The required params first, then the effect's own, then the shared ones, then the rest; the hints only the AI
     * reads come last. Params the engine sets itself are left out.
     */
    private static Set<String> candidates(final ApiType api) {
        final CardScriptParams params = WorkshopLint.params();
        final Set<String> ordered = new LinkedHashSet<>();
        params.requiredParams(api).forEach(ordered::addAll);
        final Set<String> own = params.ownParams(api);
        if (own != null) {
            ordered.addAll(own);
        }
        ordered.addAll(params.sharedParams());
        final Set<String> all = params.forApi(api);
        if (all != null) {
            all.stream().filter(p -> !params.isInternal(p)).sorted().forEach(ordered::add);
        }
        final Set<String> out = new LinkedHashSet<>();
        ordered.stream().filter(p -> !isAiHint(p)).forEach(out::add);
        ordered.stream().filter(ScriptCompletion::isAiHint).forEach(out::add);
        return out;
    }

    private static boolean isAiHint(final String param) {
        return param.length() > 2 && param.startsWith("AI") && Character.isUpperCase(param.charAt(2));
    }

    private void move(final int delta) {
        navigated = true;
        final int n = list.getModel().getSize();
        list.setSelectedIndex((list.getSelectedIndex() + delta + n) % n);
        list.ensureIndexIsVisible(list.getSelectedIndex());
    }

    private void insert() {
        final String chosen = list.getSelectedValue();
        popup.setVisible(false);
        if (chosen == null) {
            return;
        }
        try {
            text.getDocument().remove(partialStart, text.getCaretPosition() - partialStart);
            text.getDocument().insertString(partialStart, chosen + " ", null);
        } catch (final BadLocationException e) {
            // the text moved under the popup; leave it as typed
        }
    }
}

package forge.screens.workshop.controllers;

import java.awt.event.MouseEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import javax.swing.JPopupMenu;
import javax.swing.SwingUtilities;

import forge.card.CardRules;
import forge.gui.GuiUtils;
import forge.gui.framework.ICDoc;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.screens.workshop.CardFolders;
import forge.screens.workshop.views.VWorkshopCatalog;
import forge.screens.workshop.views.VWorkshopFolders;
import forge.toolbox.FOptionPane;
import forge.util.Localizer;

/**
 * The selected folder: the catalog shows its cards, the editor one of them, and new cards are saved in it. Folders
 * under custom/cards can be made, renamed and deleted here, and the open card moved between them.
 */
public enum CWorkshopFolders implements ICDoc {
    SINGLETON_INSTANCE;

    private CardFolders folders;
    /** By card name: an edited card gets new rules, but keeps its name and file. */
    private final Map<String, String> folderOf = new HashMap<>();
    private String selected;

    CWorkshopFolders() {
        VWorkshopFolders.SINGLETON_INSTANCE.setOnSelect(this::select);
        VWorkshopFolders.SINGLETON_INSTANCE.setOnMenu(this::showMenu);
    }

    @Override
    public void register() {
    }

    @Override
    public void initialize() {
    }

    @Override
    public void update() {
        if (folders == null) {
            refresh();
        }
    }

    /** Rebuilds the tree from the cards loaded now, keeping the selected folder, and shows its cards. */
    public void refresh() {
        folders = new CardFolders(new File(ForgeConstants.CARD_DATA_DIR), new File(ForgeConstants.USER_CUSTOM_CARDS_DIR));
        folderOf.clear();
        for (final PaperCard card : VWorkshopCatalog.SINGLETON_INSTANCE.allCards()) {
            final CardRules rules = card.getRules();
            if (!folderOf.containsKey(rules.getName())) {
                // a card loaded from neither folder (no file recorded) counts as cardsfolder's
                final String folder = folders.folderOf(rules);
                folderOf.put(rules.getName(), folder != null ? folder : CardFolders.CARDS);
                folders.add(folder);
            }
        }
        final String saved = selected != null ? selected : FModel.getPreferences().getPref(FPref.WORKSHOP_FOLDER);
        selected = folders.exists(saved) ? saved : CardFolders.CUSTOM;
        VWorkshopFolders.SINGLETON_INSTANCE.show(folders, selected);
        showSelected();
    }

    private void select(final String path) {
        final CCardScript script = CCardScript.SINGLETON_INSTANCE;
        final PaperCard current = script.getCurrentCard();
        final CardFolders before = folders;
        // the open card leaves the editor if it isn't in the folder: ask about unsaved changes first
        if (current != null && !inFolder(current, path) && !isEmpty(path) && !script.canSwitchAway(true)) {
            // after the click that selected the row has been handled, or it selects it again
            SwingUtilities.invokeLater(() -> VWorkshopFolders.SINGLETON_INSTANCE.show(folders, selected));
            return;
        }
        remember(path);
        // saving at the prompt can rebuild the tree with the old selection
        if (folders != before) {
            VWorkshopFolders.SINGLETON_INSTANCE.show(folders, path);
        }
        showSelected();
    }

    private void remember(final String path) {
        selected = path;
        FModel.getPreferences().setPref(FPref.WORKSHOP_FOLDER, path);
        FModel.getPreferences().save();
    }

    /**
     * Shows the selected folder's cards, and opens its first card unless the open one is in it (or is new). An empty
     * folder keeps the open card, so it can be moved there; cardsfolder itself opens none, its first card being arbitrary.
     */
    private void showSelected() {
        final VWorkshopCatalog catalog = VWorkshopCatalog.SINGLETON_INSTANCE;
        catalog.showOnly(card -> inFolder(card, selected));
        final CCardScript script = CCardScript.SINGLETON_INSTANCE;
        final PaperCard current = script.getCurrentCard();
        final boolean empty = catalog.getCardManager().getFilteredItems().isEmpty();
        if (script.isEditingNewCard() || current != null && (empty || inFolder(current, selected))) {
            if (current != null) {
                catalog.getCardManager().setSelectedItem(current);
            }
            return;
        }
        // the new pool selects its first card without opening it
        script.openCard(selected.equals(CardFolders.CARDS) ? null : catalog.getCardManager().getSelectedItem());
    }

    private boolean isEmpty(final String path) {
        return !folders.exists(path) || folders.nodeFor(path).count == 0;
    }

    private boolean inFolder(final PaperCard card, final String folder) {
        return CardFolders.inFolder(folderOf.get(card.getName()), folder);
    }

    /** Where a new card is saved: the selected folder (upcoming when it's cardsfolder itself). */
    public File newCardDir() {
        return folders.newCardDir(selected);
    }

    /** The folder menu, for folders under custom/cards: the shipped cardsfolder isn't rearranged here. */
    private void showMenu(final CardFolders.Node node, final MouseEvent e) {
        if (!CardFolders.inFolder(node.path, CardFolders.CUSTOM)) {
            return;
        }
        final boolean sub = !node.path.equals(CardFolders.CUSTOM);
        final PaperCard card = CCardScript.SINGLETON_INSTANCE.getCurrentCard();
        final String cardFolder = card == null ? null : folderOf.get(card.getName());
        final boolean movable = cardFolder != null && CardFolders.inFolder(cardFolder, CardFolders.CUSTOM) && !cardFolder.equals(node.path);
        final JPopupMenu menu = new JPopupMenu();
        GuiUtils.addMenuItem(menu, msg("lblWorkshopNewFolder"), null, () -> newFolder(node));
        GuiUtils.addMenuItem(menu, msg("lblWorkshopRenameFolder"), null, () -> rename(node), sub);
        GuiUtils.addMenuItem(menu, msg("lblWorkshopDeleteFolder"), null, () -> delete(node), sub);
        if (card != null) {
            GuiUtils.addSeparator(menu);
            GuiUtils.addMenuItem(menu, msg("lblWorkshopMoveCardHere", card.getName()), null, () -> move(card, node), movable);
        }
        menu.show(e.getComponent(), e.getX(), e.getY());
    }

    private void newFolder(final CardFolders.Node parent) {
        final String name = askName(parent.dir, null);
        if (name == null) {
            return;
        }
        if (!new File(parent.dir, name).mkdirs()) {
            fail(name);
            return;
        }
        selectAfterChange(parent.path + "/" + name);
    }

    /** Renames a folder; the cards in it keep working because each card's file path is updated with it. */
    private void rename(final CardFolders.Node node) {
        if (CCardScript.SINGLETON_INSTANCE.hasChanges()) {
            FOptionPane.showErrorDialog(msg("lblWorkshopSaveFirst"));
            return;
        }
        final File parentDir = node.dir.getParentFile();
        final String name = askName(parentDir, node.name());
        if (name == null || name.equals(node.name())) {
            return;
        }
        final File target = new File(parentDir, name);
        try {
            if (name.equalsIgnoreCase(node.name())) {
                // a change of case only: Windows sees the target as the folder itself, so go by a temporary name
                final File step = new File(parentDir, name + ".renaming");
                Files.move(node.dir.toPath(), step.toPath());
                Files.move(step.toPath(), target.toPath());
            } else {
                Files.move(node.dir.toPath(), target.toPath());
            }
        } catch (final IOException ex) {
            fail(ex.getMessage());
            return;
        }
        final String from = node.dir.getAbsolutePath() + File.separator;
        for (final PaperCard card : VWorkshopCatalog.SINGLETON_INSTANCE.allCards()) {
            final String path = card.getRules().getPath();
            if (path != null && new File(path).getAbsolutePath().startsWith(from)) {
                card.getRules().setPath(new File(target, new File(path).getAbsolutePath().substring(from.length())).getPath());
            }
        }
        final String parentPath = node.path.substring(0, node.path.lastIndexOf('/'));
        final boolean inside = CardFolders.inFolder(selected, node.path);
        reopenCurrent();
        selectAfterChange(inside ? parentPath + "/" + name + selected.substring(node.path.length()) : selected);
    }

    private void delete(final CardFolders.Node node) {
        final String[] files = node.dir.list();
        if (files != null && files.length > 0) {
            FOptionPane.showErrorDialog(msg("lblWorkshopFolderNotEmpty", node.path));
            return;
        }
        if (!FOptionPane.showConfirmDialog(msg("lblWorkshopDeleteFolderConfirm", node.path))) {
            return;
        }
        if (!node.dir.delete()) {
            fail(node.path);
            return;
        }
        selectAfterChange(CardFolders.inFolder(selected, node.path) ? node.path.substring(0, node.path.lastIndexOf('/')) : selected);
    }

    /** Moves the open card's script into a folder, and selects that folder with the card still open. */
    private void move(final PaperCard card, final CardFolders.Node node) {
        if (CCardScript.SINGLETON_INSTANCE.hasChanges()) {
            FOptionPane.showErrorDialog(msg("lblWorkshopSaveFirst"));
            return;
        }
        final File source = new File(card.getRules().getPath());
        final File target = new File(node.dir, source.getName());
        if (target.exists()) {
            fail(target.getPath());
            return;
        }
        try {
            Files.createDirectories(node.dir.toPath());
            Files.move(source.toPath(), target.toPath());
        } catch (final IOException ex) {
            fail(ex.getMessage());
            return;
        }
        for (final PaperCard printing : VWorkshopCatalog.SINGLETON_INSTANCE.allCards()) {
            if (printing.getName().equals(card.getName())) {
                printing.getRules().setPath(target.getPath());
            }
        }
        reopenCurrent();
        selectAfterChange(node.path);
    }

    private void selectAfterChange(final String path) {
        remember(path);
        refresh();
    }

    /** Opens the open card again from its file, which a rename or move has changed. */
    private static void reopenCurrent() {
        final CCardScript script = CCardScript.SINGLETON_INSTANCE;
        if (script.getCurrentCard() != null) {
            script.openCard(script.getCurrentCard());
        }
    }

    /** Asks for a folder name that can be made in {@code dir}; null if cancelled. */
    private static String askName(final File dir, final String current) {
        String name = current;
        while (true) {
            name = FOptionPane.showInputDialog(msg("lblWorkshopFolderName"),
                msg(current == null ? "lblWorkshopNewFolder" : "lblWorkshopRenameFolder"), null, name);
            if (name == null) {
                return null;
            }
            name = name.trim();
            // Windows drops a trailing dot, so the folder on disk wouldn't match the name the cards record
            final boolean valid = !name.isEmpty() && !name.endsWith(".") && !name.matches(".*[/\\\\:*?\"<>|].*");
            if (name.equals(current) || valid && (!new File(dir, name).exists() || name.equalsIgnoreCase(current))) {
                return name;
            }
            FOptionPane.showErrorDialog(msg("lblWorkshopBadFolderName"));
        }
    }

    private static void fail(final String what) {
        FOptionPane.showErrorDialog(msg("lblWorkshopFileError", what));
    }

    private static String msg(final String key, final Object... args) {
        return Localizer.getInstance().getMessage(key, args);
    }
}

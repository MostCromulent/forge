package forge.screens.workshop.views;

import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Collections;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTree;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreeNode;
import javax.swing.tree.TreePath;
import javax.swing.tree.TreeSelectionModel;

import forge.gui.framework.DragCell;
import forge.gui.framework.DragTab;
import forge.gui.framework.EDocID;
import forge.gui.framework.IVDoc;
import forge.localinstance.skin.FSkinProp;
import forge.screens.workshop.CardFolders;
import forge.screens.workshop.controllers.CWorkshopFolders;
import forge.toolbox.FScrollPane;
import forge.toolbox.FSkin;
import forge.toolbox.FTextField;
import forge.util.Localizer;
import net.miginfocom.swing.MigLayout;

/** The folders card scripts are loaded from. Selecting one shows its cards in the catalog. */
public enum VWorkshopFolders implements IVDoc<CWorkshopFolders> {
    SINGLETON_INSTANCE;

    private DragCell parentCell;
    private final DragTab tab = new DragTab(Localizer.getInstance().getMessage("lblWorkshopFolders"));
    private final JTree tree = new RowTree();
    private final FScrollPane scroll = new FScrollPane(tree, true);
    private final FTextField filter = new FTextField.Builder().ghostText(Localizer.getInstance().getMessage("lblWorkshopFilterFolders")).build();
    private Consumer<String> onSelect = p -> { };
    private BiConsumer<CardFolders.Node, MouseEvent> onMenu = (n, e) -> { };
    private CardFolders shown;
    private String shownSelected;

    VWorkshopFolders() {
        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.setOpaque(false);
        tree.setFont(WorkshopStyle.body());
        tree.setRowHeight(0);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.setCellRenderer(new Renderer());
        tree.setBorder(BorderFactory.createEmptyBorder(4, 2, 4, 2));
        tree.addTreeSelectionListener(e -> {
            final CardFolders.Node n = nodeAt(e.getNewLeadSelectionPath());
            if (n != null) {
                shownSelected = n.path;
                onSelect.accept(n.path);
            }
        });
        tree.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                popup(e);
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                popup(e);
            }

            private void popup(final MouseEvent e) {
                if (!e.isPopupTrigger()) {
                    return;
                }
                final CardFolders.Node n = nodeAt(tree.getClosestPathForLocation(e.getX(), e.getY()));
                if (n != null) {
                    onMenu.accept(n, e);
                }
            }
        });
        filter.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                refilter();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                refilter();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
            }
        });
    }

    public void setOnMenu(final BiConsumer<CardFolders.Node, MouseEvent> onMenu) {
        this.onMenu = onMenu;
    }

    private void refilter() {
        if (shown != null) {
            show(shown, shownSelected);
        }
    }

    public void setOnSelect(final Consumer<String> onSelect) {
        this.onSelect = onSelect;
    }

    /**
     * Shows the folders, and selects one without telling the listener. With text in the filter, only the folders whose
     * name holds it show, with the folders above them, all opened.
     */
    public void show(final CardFolders folders, final String selected) {
        shown = folders;
        shownSelected = selected;
        final String text = filter.getText().trim().toLowerCase(Locale.ROOT);
        final DefaultMutableTreeNode root = new DefaultMutableTreeNode();
        for (final CardFolders.Node r : folders.roots()) {
            final DefaultMutableTreeNode t = treeNode(r, text);
            if (t != null) {
                root.add(t);
            }
        }
        if (root.getChildCount() == 0) {
            root.add(new DefaultMutableTreeNode(Localizer.getInstance().getMessage("lblWorkshopNoFolderMatch")));
        }
        final Consumer<String> listener = onSelect;
        onSelect = p -> { };
        tree.setModel(new DefaultTreeModel(root));
        if (!text.isEmpty()) {
            for (int i = 0; i < tree.getRowCount(); i++) {
                tree.expandRow(i);
            }
        }
        // custom/cards open, cardsfolder's many folders closed
        for (int i = tree.getRowCount() - 1; i >= 0; i--) {
            final CardFolders.Node n = nodeAt(tree.getPathForRow(i));
            if (n != null && n.path.equals(CardFolders.CUSTOM)) {
                tree.expandRow(i);
            }
        }
        select(root, selected);
        onSelect = listener;
    }

    private void select(final DefaultMutableTreeNode root, final String path) {
        for (final TreeNode node : Collections.list(root.depthFirstEnumeration())) {
            final DefaultMutableTreeNode t = (DefaultMutableTreeNode) node;
            if (t.getUserObject() instanceof CardFolders.Node n && n.path.equals(path)) {
                final TreePath tp = new TreePath(t.getPath());
                tree.expandPath(tp.getParentPath());
                tree.setSelectionPath(tp);
                tree.scrollPathToVisible(tp);
                return;
            }
        }
    }

    /** A folder and its subfolders, keeping only those matching the filter text and the folders above them. */
    private static DefaultMutableTreeNode treeNode(final CardFolders.Node n, final String text) {
        final DefaultMutableTreeNode t = new DefaultMutableTreeNode(n);
        for (final CardFolders.Node c : n.children.values()) {
            final DefaultMutableTreeNode child = treeNode(c, text);
            if (child != null) {
                t.add(child);
            }
        }
        return text.isEmpty() || t.getChildCount() > 0 || n.name().toLowerCase(Locale.ROOT).contains(text) ? t : null;
    }

    private static CardFolders.Node nodeAt(final TreePath path) {
        return path != null && path.getLastPathComponent() instanceof DefaultMutableTreeNode t
            && t.getUserObject() instanceof CardFolders.Node n ? n : null;
    }

    /**
     * A tree painted as the catalog's rows are: zebra stripes in the skin's colours, the selected row highlighted
     * across the whole width, and a click anywhere on a row selecting it.
     */
    private static final class RowTree extends JTree {
        private static final FSkin.SkinColor BACK = FSkin.getColor(FSkin.Colors.CLR_ZEBRA);
        private static final FSkin.SkinColor ALT = BACK.getContrastColor(-20);
        private static final FSkin.SkinColor SELECTED = FSkin.getColor(FSkin.Colors.CLR_ACTIVE);

        RowTree() {
            super(new DefaultTreeModel(new DefaultMutableTreeNode()));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(final MouseEvent e) {
                    // the tree selects on a left click on the name itself; this covers the rest of the row
                    final int row = getClosestRowForLocation(e.getX(), e.getY());
                    final Rectangle bounds = row < 0 ? null : getRowBounds(row);
                    if (SwingUtilities.isLeftMouseButton(e) && bounds != null && !isRowSelected(row)
                            && e.getY() >= bounds.y && e.getY() < bounds.y + bounds.height && e.getX() >= bounds.x + bounds.width) {
                        setSelectionRow(row);
                    }
                }
            });
        }

        @Override
        protected void paintComponent(final Graphics g) {
            g.setColor(BACK.getColor());
            g.fillRect(0, 0, getWidth(), getHeight());
            for (int row = 0; row < getRowCount(); row++) {
                final Rectangle r = getRowBounds(row);
                g.setColor(isRowSelected(row) ? SELECTED.getColor() : row % 2 == 1 ? ALT.getColor() : BACK.getColor());
                g.fillRect(0, r.y, getWidth(), r.height);
            }
            super.paintComponent(g);
        }

        /** Fills the panel's height, so the stripes' ground reaches its bottom. */
        @Override
        public boolean getScrollableTracksViewportHeight() {
            return getParent() != null && getPreferredSize().height < getParent().getHeight();
        }
    }

    /** A folder's name and, muted, how many cards it holds. */
    private static final class Renderer extends DefaultTreeCellRenderer {
        Renderer() {
            // the renderer paints these itself, over the label's own background
            setBackgroundNonSelectionColor(new Color(0, 0, 0, 0));
            setBackgroundSelectionColor(new Color(0, 0, 0, 0));
            setBorderSelectionColor(null);
            setTextNonSelectionColor(WorkshopStyle.text());
            setTextSelectionColor(WorkshopStyle.text());
        }

        @Override
        public Component getTreeCellRendererComponent(final JTree tree, final Object value, final boolean selected,
                final boolean expanded, final boolean leaf, final int row, final boolean hasFocus) {
            final JLabel label = (JLabel) super.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, false);
            final CardFolders.Node n = value instanceof DefaultMutableTreeNode t && t.getUserObject() instanceof CardFolders.Node f ? f : null;
            label.setFont(WorkshopStyle.body());
            label.setIcon(n != null ? FOLDER : null);
            if (n == null) {
                label.setForeground(WorkshopStyle.muted());
            }
            label.setBorder(BorderFactory.createEmptyBorder(3, 2, 3, 6));
            if (n != null) {
                final String muted = String.format("#%06x", WorkshopStyle.muted().getRGB() & 0xffffff);
                label.setText("<html>" + escape(n.name()) + (n.count > 0
                    ? "&nbsp;&nbsp;<font color='" + muted + "'>" + String.format("%,d", n.count) + "</font>" : "") + "</html>");
            }
            return label;
        }

        private static String escape(final String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }

    /** The skin's folder icon, at the size of a line of text. */
    private static final Icon FOLDER = FSkin.getIcon(FSkinProp.ICO_FOLDER).resize(16, 16).getIcon();

    @Override
    public EDocID getDocumentID() {
        return EDocID.WORKSHOP_FOLDERS;
    }

    @Override
    public DragTab getTabLabel() {
        return tab;
    }

    @Override
    public CWorkshopFolders getLayoutControl() {
        return CWorkshopFolders.SINGLETON_INSTANCE;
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
        body.add(filter, "w 100%, h 24!, gapbottom 2");
        body.add(scroll, "w 100%, push, grow");
    }
}

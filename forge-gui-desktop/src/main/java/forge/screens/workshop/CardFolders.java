package forge.screens.workshop;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import forge.card.CardRules;

/**
 * The folders card scripts are loaded from, as a tree: cardsfolder and custom/cards, each with the subfolders that
 * hold cards. A folder is named by its path from the top, such as {@code custom/cards/my set}.
 */
public final class CardFolders {
    public static final String CARDS = "cardsfolder";
    public static final String CUSTOM = "custom/cards";

    /** One folder: its path, the folder on disk, how many cards it and its subfolders hold, and its subfolders. */
    public static final class Node {
        public final String path;
        public final File dir;
        public final Map<String, Node> children = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        public int count;

        Node(final String path, final File dir) {
            this.path = path;
            this.dir = dir;
        }

        public String name() {
            return path.equals(CARDS) || path.equals(CUSTOM) ? path : path.substring(path.lastIndexOf('/') + 1);
        }

        @Override
        public String toString() {
            return name();
        }

        Node child(final String name) {
            return children.computeIfAbsent(name, n -> new Node(path + "/" + n, new File(dir, n)));
        }
    }

    private final File cardsDir, customDir;
    private final Node cards, custom;

    public CardFolders(final File cardsDir, final File customDir) {
        this.cardsDir = cardsDir;
        this.customDir = customDir;
        cards = new Node(CARDS, cardsDir);
        custom = new Node(CUSTOM, customDir);
        // empty folders under custom/cards too, so a new card can be saved into one
        if (customDir.isDirectory()) {
            try (Stream<Path> dirs = Files.walk(customDir.toPath())) {
                dirs.filter(Files::isDirectory).filter(d -> !d.equals(customDir.toPath()))
                    .forEach(d -> nodeFor(CUSTOM + "/" + customDir.toPath().relativize(d).toString().replace('\\', '/')));
            } catch (final IOException e) {
                // the folders that hold cards still show
            }
        }
    }

    public List<Node> roots() {
        return List.of(cards, custom);
    }

    /** Counts a card in its folder and every folder above it. */
    public void add(final CardRules rules) {
        final String folder = folderOf(rules);
        for (Node n = folder == null ? null : nodeFor(folder), up; n != null; n = up) {
            n.count++;
            final int slash = n.path.lastIndexOf('/');
            up = n == cards || n == custom ? null : nodeFor(n.path.substring(0, slash));
        }
    }

    /**
     * The folder a card's script is in, from the file it was loaded from: under cardsfolder (a file, or an entry of
     * its zip) or under custom/cards. Null if it was loaded from neither.
     */
    public String folderOf(final CardRules rules) {
        final String path = rules.getPath();
        if (path == null) {
            return null;
        }
        final Path file = Path.of(path);
        if (!file.isAbsolute()) {
            return under(CARDS, file.getParent());                       // an entry of cardsfolder's zip
        }
        final Path f = file.toAbsolutePath().normalize();
        final Path customRoot = customDir.toPath().toAbsolutePath().normalize();
        final Path cardsRoot = cardsDir.toPath().toAbsolutePath().normalize();
        if (f.startsWith(customRoot)) {
            return under(CUSTOM, customRoot.relativize(f).getParent());
        }
        return f.startsWith(cardsRoot) ? under(CARDS, cardsRoot.relativize(f).getParent()) : null;
    }

    private static String under(final String root, final Path rel) {
        return rel == null || rel.toString().isEmpty() ? root : root + "/" + rel.toString().replace('\\', '/');
    }

    /** True if a card's folder is this folder or one inside it. */
    public static boolean inFolder(final String cardFolder, final String folder) {
        return cardFolder != null && (cardFolder.equals(folder) || cardFolder.startsWith(folder + "/"));
    }

    private Node rootOf(final String path) {
        return inFolder(path, CARDS) ? cards : inFolder(path, CUSTOM) ? custom : null;
    }

    public boolean exists(final String path) {
        final Node root = rootOf(path);
        Node n = root;
        if (root != null && path.length() > root.path.length()) {
            for (final String name : path.substring(root.path.length() + 1).split("/")) {
                n = n == null ? null : n.children.get(name);
            }
        }
        return n != null;
    }

    /** The folder named by a path, made if it isn't in the tree yet; null for a path outside both roots. */
    public Node nodeFor(final String path) {
        final Node root = rootOf(path);
        if (root == null) {
            return null;
        }
        Node n = root;
        if (path.length() > root.path.length()) {
            for (final String name : path.substring(root.path.length() + 1).split("/")) {
                n = n.child(name);
            }
        }
        return n;
    }

    /** Where a new card goes when this folder is selected: its own folder, but upcoming for cardsfolder itself. */
    public File newCardDir(final String folder) {
        final Node n = nodeFor(folder);
        if (n == null || n == cards) {
            return new File(cardsDir, "upcoming");
        }
        return n.dir;
    }
}

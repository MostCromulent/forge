package forge.screens.workshop.views;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Rectangle;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;

import forge.game.ability.ApiType;
import forge.gui.WrapLayout;
import forge.gui.card.CardScriptParams;
import forge.toolbox.FLabel;
import forge.toolbox.FSkin;
import forge.util.Localizer;
import net.miginfocom.swing.MigLayout;

/** The parameters the effect on the caret's line accepts, under the script. Clicking one adds it to the line. */
public final class ParameterSection extends JPanel {

    private static final Pattern PARAM = Pattern.compile("\\b([A-Za-z][A-Za-z0-9]*)\\$");
    private static final Color SET = WorkshopStyle.SET;
    private static final Color MISSING = WorkshopStyle.ERROR;

    private final TrackingPanel content = new TrackingPanel();
    private Consumer<String> onPick = p -> { };
    private Runnable refresh = () -> { };
    private boolean showAllShared;

    ParameterSection() {
        super(new BorderLayout());
        setOpaque(false);
        setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, FSkin.getColor(FSkin.Colors.CLR_BORDERS).getColor()));
        content.setLayout(new MigLayout("insets 6 8 6 8, gap 8 2, wrap 2", "[" + labelWidth() + "!][grow,fill]"));
        content.setOpaque(false);
        add(content, BorderLayout.CENTER);
        // the chip rows wrap to the width, so the section's height is only known once the width is
        addComponentListener(new ComponentAdapter() {
            private int laidOutHeight = -1;

            @Override
            public void componentResized(final ComponentEvent e) {
                final int wanted = getPreferredSize().height;
                if (wanted != laidOutHeight && getParent() != null) {
                    laidOutHeight = wanted;
                    SwingUtilities.invokeLater(() -> getParent().revalidate());
                }
            }
        });
        showIdle();
    }



    public void setOnPick(final Consumer<String> onPick0) {
        onPick = onPick0;
    }

    /** Called again when "all shared" is toggled, so the section can be rebuilt for the same line. */
    public void setRefresh(final Runnable refresh0) {
        refresh = refresh0;
    }

    public void showIdle() {
        content.removeAll();
        content.add(muted(msg("lblWorkshopParamsIdle")), "span 2");
        relayout();
    }

    /** {@code kind} is the line's spell, ability or sub-ability label; {@code line} the line's text. */
    public void show(final int lineNumber, final ApiType api, final String kind, final String line, final CardScriptParams params) {
        content.removeAll();
        final JPanel head = new JPanel(new MigLayout("insets 0, gap 6, fillx"));
        head.setOpaque(false);
        head.add(muted(msg("lblWorkshopLineHeading", lineNumber)));
        head.add(WorkshopStyle.label(api.toString(), WorkshopStyle.code(), WorkshopStyle.text()));
        head.add(muted(kind));
        final Set<String> own = params.ownParams(api);
        if (own == null) {
            content.add(head, "span 2");
            content.add(muted(msg("lblWorkshopParamsUndeclared", api.toString())), "span 2");
            relayout();
            return;
        }
        head.add(muted(msg("lblWorkshopParamsHint")), "gapleft push");
        content.add(head, "span 2, growx, gapbottom 4");

        final Set<String> onLine = new HashSet<>();
        final Matcher m = PARAM.matcher(line);
        while (m.find()) {
            onLine.add(m.group(1));
        }

        final JPanel required = chipRow();
        final Set<String> requiredNames = new HashSet<>();
        for (final List<String> group : params.requiredParams(api)) {
            requiredNames.addAll(group);
            final boolean met = group.stream().anyMatch(onLine::contains);
            if (group.size() > 1) {
                required.add(muted(msg("lblWorkshopOneOf") + ":"));
            }
            for (final String p : group) {
                required.add(chip(p, onLine.contains(p) ? SET : met ? null : MISSING));
            }
        }
        if (required.getComponentCount() == 0) {
            required.add(muted("-"));
        }
        addRow(msg("lblWorkshopRequired"), required);

        // the effect's own params before the hints only the AI reads
        final List<String> optional = new ArrayList<>();
        own.stream().filter(p -> !requiredNames.contains(p) && !p.startsWith("AI")).forEach(optional::add);
        own.stream().filter(p -> !requiredNames.contains(p) && p.startsWith("AI")).forEach(optional::add);
        final JPanel optionalRow = chipRow();
        for (final String p : optional) {
            optionalRow.add(chip(p, onLine.contains(p) ? SET : null));
        }
        addRow(msg("lblWorkshopOptional"), optionalRow);

        final JPanel shared = chipRow();
        for (final String p : params.sharedParams()) {
            if (onLine.contains(p) || showAllShared) {
                shared.add(chip(p, onLine.contains(p) ? SET : null));
            }
        }
        shared.add(new FLabel.Builder().text(msg(showAllShared ? "lblWorkshopFewerShared" : "lblWorkshopAllShared"))
            .fontSize(WorkshopStyle.BODY).hoverable().cmdClick(() -> {
                showAllShared = !showAllShared;
                refresh.run();
            }).build());
        addRow(msg("lblWorkshopEveryAbility"), shared);
        relayout();
    }

    private void addRow(final String label, final JPanel chips) {
        // the chips' border and row gap put their text 5px down; the label's baseline follows it
        content.add(muted(label), "aligny top, gaptop 5");
        content.add(chips, "growx, wmin 0");
    }

    private static JPanel chipRow() {
        final JPanel row = new JPanel(new WrapLayout(FlowLayout.LEFT, 4, 3));
        row.setOpaque(false);
        return row;
    }

    /** {@code state} colours the text: green when on the line, red with a "!" when required and missing. */
    private JComponent chip(final String param, final Color state) {
        final String mark = state == MISSING ? "! " : "";
        final JLabel chip = WorkshopStyle.label(mark + param, WorkshopStyle.code(), state != null ? state : WorkshopStyle.text());
        final Color face = FSkin.getColor(FSkin.Colors.CLR_INACTIVE).getColor();
        final Color hover = FSkin.getColor(FSkin.Colors.CLR_ACTIVE).getColor();
        chip.setOpaque(true);
        chip.setBackground(face);
        chip.setHorizontalAlignment(SwingConstants.CENTER);
        chip.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
        chip.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        chip.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                onPick.accept(param);
            }

            @Override
            public void mouseEntered(final MouseEvent e) {
                chip.setBackground(hover);
            }

            @Override
            public void mouseExited(final MouseEvent e) {
                chip.setBackground(face);
            }
        });
        // sized from the painted glyph widths, which run wider than the whole-pixel ones Swing measures with
        chip.setPreferredSize(new Dimension(WorkshopStyle.paintedWidth(chip.getFont(), chip.getText()) + 12, chip.getPreferredSize().height));
        return chip;
    }

    /** The widest row label, so the chips of every row start at one edge. */
    private static int labelWidth() {
        int width = 0;
        for (final String key : new String[] {"lblWorkshopRequired", "lblWorkshopOptional", "lblWorkshopEveryAbility"}) {
            width = Math.max(width, muted(msg(key)).getPreferredSize().width);
        }
        return width + 4;
    }

    private static JLabel muted(final String text) {
        return WorkshopStyle.label(text, WorkshopStyle.body(), WorkshopStyle.muted());
    }

    private void relayout() {
        content.revalidate();
        content.repaint();
        if (getParent() != null) {
            getParent().revalidate(); // the section grows or shrinks with its rows
        }
    }

    private static String msg(final String key, final Object... args) {
        return Localizer.getInstance().getMessage(key, args);
    }

    /** Follows the viewport's width, so the chip rows wrap instead of scrolling sideways. */
    static final class TrackingPanel extends JPanel implements Scrollable {
        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(final Rectangle r, final int orientation, final int direction) {
            return 12;
        }

        @Override
        public int getScrollableBlockIncrement(final Rectangle r, final int orientation, final int direction) {
            return r.height;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}

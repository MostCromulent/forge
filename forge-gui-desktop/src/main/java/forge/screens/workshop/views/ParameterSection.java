package forge.screens.workshop.views;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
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

import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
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
public final class ParameterSection extends TrackingPanel {

    private static final Color SET = WorkshopStyle.SET;
    private static final Color MISSING = WorkshopStyle.ERROR;

    private final JPanel content = new JPanel();
    private Consumer<String> onPick = p -> { };
    private Runnable refresh = () -> { };
    private boolean showAllShared;

    ParameterSection() {
        setLayout(new BorderLayout());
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
        showIdle("lblWorkshopParamsIdle");
    }

    /** No parameters to show, and why, by its message key. */
    public void showIdle(final String key) {
        content.removeAll();
        content.add(muted(msg(key)), "span 2");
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
        final Matcher m = VCardScript.PARAM.matcher(line);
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

    /** {@code state} colours the text: green with a drawn tick when on the line, red with a "!" when required and missing. */
    private JComponent chip(final String param, final Color state) {
        final String mark = state == MISSING ? "! " : "";
        final JLabel chip = WorkshopStyle.label(mark + param, WorkshopStyle.code(), state != null ? state : WorkshopStyle.text());
        if (state == SET) {
            chip.setIcon(new TickIcon(chip.getFont().getSize(), state));
            chip.setIconTextGap(4);
        }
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
        final int icon = chip.getIcon() != null ? chip.getIcon().getIconWidth() + chip.getIconTextGap() : 0;
        chip.setPreferredSize(new Dimension(WorkshopStyle.paintedWidth(chip.getFont(), chip.getText()) + 12 + icon, chip.getPreferredSize().height));
        return chip;
    }

    /** A tick drawn in the text colour: the code font has no tick glyph, and "+" reads as "add". */
    private static final class TickIcon implements Icon {
        private final int size;
        private final Color color;

        TickIcon(final int size, final Color color) {
            this.size = size;
            this.color = color;
        }

        @Override
        public void paintIcon(final Component c, final Graphics g0, final int x, final int y) {
            final Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(color);
            g.setStroke(new BasicStroke(Math.max(1.5f, size / 7f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawPolyline(new int[] {x + 1, x + size * 2 / 5, x + size - 1}, new int[] {y + size / 2, y + size - 2, y + 2}, 3);
            g.dispose();
        }

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }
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
}

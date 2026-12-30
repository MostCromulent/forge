package forge.ai;

import static forge.ai.ManaSources.COLORS;
import static forge.ai.ManaSources.NO_GENERIC;
import static forge.ai.ManaSources.NO_INPUT;
import static forge.ai.ManaSources.SNOW;
import static forge.ai.ManaSources.TYPES;

import forge.ai.AiCardMemory.MemorySet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.combat.CombatUtil;
import forge.game.cost.CostPayment;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.ai.ManaSources.Option;
import forge.ai.ManaSources.Source;
import forge.util.TextUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Plans a whole mana payment before anything is activated, and pays it.
 * <p>
 * Model: {@link ManaSources} turns each usable mana ability into options, each a list of mana units with a price.
 * The cost becomes a list of demands, each a mask of the mana types that pay it. A filter's own cost and the costs
 * of the cards in hand are demands too.
 * <p>
 * Solver: a minimum-price assignment of demands to units, inside a small search over the sources that add several
 * mana, cost mana or use another card. The check, the preview and the payment search the same options. The payment
 * checks the plan against the game before each activation and plans the rest again if it no longer fits.
 * <p>
 * What makes one plan better than another is the list in {@link Preference} and nothing else.
 */
final class ManaPlanner {

    enum Mode { CHECK, PLAN, PAY }

    /**
     * What a payment prefers, the most important first. A price holds one number for each line, and of two prices the
     * better one has the lower number in the first line where they differ. So nothing in a later line outweighs an
     * earlier one on any board, and a new preference is a new line here with the code that counts it. What one
     * source decides is counted in setPrices, what the whole plan decides where the plan is put together.
     */
    enum Preference {
        /** The spell is paid with the color it asks for (AIManaPref), a converge spell with many colors. */
        ASKED_COLORS,
        /** Little is lost for good, in the points of the constants below: life, sources that are used up, counters, cards. */
        LOSS,
        /** The cards in hand that the untapped sources and the mana left in the pool could still pay for stay castable. */
        HELD_CARDS,
        /** Sources of the kind the spell asks for are used (AIPreference:ManaFrom). */
        ASKED_SOURCES,
        /** Creatures that can still attack or block, and permanents with other abilities, stay untapped. */
        UTILITY,
        /** The tapped sources could make little mana: the most a source makes for free, less the mana a filter takes in. */
        WASTE,
        /** Few sources are tapped. */
        SOURCES,
        /** Mana that keeps the spell from being countered is used. */
        UNCOUNTERABLE,
        /** Each color keeps an untapped source. */
        SPARE_COLORS,
        /** The source that makes fewer colors is tapped. */
        FLEXIBILITY,
        /** Earlier sources are tapped. */
        ORDER,
        /** While paying, mana in the pool is spent before more is made. A spare color or a held card counts on a filter last. */
        TIMING
    }

    private static final int WIDTH = Preference.values().length;
    private static final long[] FREE = new long[WIDTH];
    private static final long[] NO_SPARE = only(Preference.SPARE_COLORS, 1);
    private static final long[] SOONER = only(Preference.TIMING, -1);
    private static final long[] LATER = only(Preference.TIMING, 1);
    private static final long[] LAST = only(Preference.TIMING, 2);

    /** What a point of life costs while the payment leaves 10 life or more. */
    private static final int LIFE_POINT = 60;
    /** A point of life costs this divided by the life it leaves, if that is more: 120 at 5 life left, 300 at 2, 600 at 1. */
    private static final int LIFE_AT_STAKE = 600;
    /**
     * A source that is used up (Treasure, Lotus Petal, a Spirit Guide) is worth 1 life and no more, and so is a counter:
     * any number below 30 of them is spent before one more life than their number is paid.
     */
    static final int ONE_SHOT = LIFE_POINT + 2;
    static final int COUNTER = LIFE_POINT + 1;
    /** A sacrificed land is worth 10 life. */
    static final int PERMANENT = 10 * LIFE_POINT;
    /** A card or nontoken permanent that another card's mana ability gives up is worth 5 life. */
    static final int CARD = 5 * LIFE_POINT;

    private static final int LEAF_CAP = 400;
    private static final int CHECK_LEAF_CAP = 2000;
    private static final int MAX_REPLANS = 12;

    /** Mana in the pool that an outer payment keeps for itself while a filter's own cost is paid. */
    private static final ThreadLocal<Map<Mana, Integer>> RESERVED = ThreadLocal.withInitial(IdentityHashMap::new);

    private static long[] only(final Preference preference, final long number) {
        final long[] price = new long[WIDTH];
        price[preference.ordinal()] = number;
        return price;
    }

    private static boolean less(final long[] a, final long[] b) {
        return compare(a, 0, b, 0, WIDTH) < 0;
    }

    /** Compares the {@code width} numbers of a from index {@code i} on with those of b from index {@code j} on. */
    private static int compare(final long[] a, final int i, final long[] b, final int j, final int width) {
        for (int k = 0; k < width; k++) {
            if (a[i + k] != b[j + k]) {
                return a[i + k] < b[j + k] ? -1 : 1;
            }
        }
        return 0;
    }

    private static long[] sum(final long[] a, final long[] b) {
        final long[] sum = a.clone();
        for (int k = 0; k < WIDTH; k++) {
            sum[k] += b[k];
        }
        return sum;
    }

    /** A price as text, without the lines that are 0. */
    static String priceText(final long[] price) {
        final StringBuilder text = new StringBuilder();
        for (final Preference p : Preference.values()) {
            if (price[p.ordinal()] != 0) {
                text.append(text.length() == 0 ? "" : " ").append(p).append('=').append(price[p.ordinal()]);
            }
        }
        return text.length() == 0 ? "0" : text.toString();
    }

    private enum Kind { COST, INPUT, DUE, HELD, SPARE }

    /** One mana that has to be paid. */
    private record Demand(Kind kind, int accept, boolean snow, boolean generic, boolean lifeOk, Option owner) {
        boolean paidBy(final int unit) {
            return (unit & accept) != 0 && (!snow || (unit & SNOW) != 0) && (!generic || (unit & NO_GENERIC) == 0)
                    && ((unit & NO_INPUT) == 0 || kind != Kind.INPUT && kind != Kind.DUE);
        }
    }

    private enum From { POOL, CHOSEN, STEP, SIMPLE, IDLE, ANY, LIFE, DUMMY }

    /** One thing that can pay a demand: a mana in the pool, a unit of an option, a simple source, 2 life. */
    private record Column(From from, int unit, Source source, Option option, int unitIndex, Mana mana) {
    }

    private static final class Assignment {
        final long[] total = new long[WIDTH];
        List<Demand> rows;
        List<Column> columns;
        int[] columnOfRow;
        Option[] chosen;
    }

    /** One activation of the plan, with the demand each of its mana pays. */
    private static final class Step {
        final Option option;
        final Demand[] pays;

        Step(final Option option) {
            this.option = option;
            this.pays = new Demand[option.units.length];
        }
    }

    private static final class Plan {
        final List<Step> steps = new ArrayList<>();
        final List<Mana> poolMana = new ArrayList<>();
        final Set<Mana> keptMana = Collections.newSetFromMap(new IdentityHashMap<>());
        int lifePayments;
        /** All the life the plan spends. */
        int life;
        /** The colors of the mana the plan pays the cost with. */
        int colors;
        long[] total;

        List<SpellAbility> abilities() {
            final List<SpellAbility> list = new ArrayList<>(steps.size());
            for (final Step s : steps) {
                list.add(s.option.ma);
            }
            return list;
        }

        @Override
        public String toString() {
            final StringBuilder text = new StringBuilder();
            for (final Step s : steps) {
                text.append(s.option.ma.getHostCard()).append(", ");
            }
            return text + "pool mana " + poolMana + ", life for mana " + 2 * lifePayments + ", price " + priceText(total);
        }
    }

    private final Player ai;
    private final SpellAbility sa;
    private final ManaPool pool;
    private final boolean effect;
    private final int reservedLife;

    private final ManaSources board;
    private final List<Source> simple;
    private final List<Source> complex;
    private final List<Mana> poolMana = new ArrayList<>();
    /** Mana in the pool that the plan leaves for the cards in hand; the payment takes it last. */
    private Set<Mana> kept = Collections.emptySet();
    private int lifeUnits;
    private boolean mortal;
    /** The price of each point of life in the plan being worked out. */
    private int lifePrice = LIFE_POINT;
    private long[] twoLife = FREE;
    private final boolean converge;
    /** The color the spell asks to be paid with, and with how many mana of it (AIManaPref). */
    private byte wishColor;
    private int wishCount;
    /** The kind of source the spell asks to be paid with: Snow, Treasure or TreasureMax. */
    private String wishKind = "";
    private Card wishedTreasure;
    /** The options have their prices, and the search looks for the best plan and not for any. */
    private boolean priced;
    private boolean capped;

    private ManaPlanner(final Player ai, final SpellAbility sa, final boolean checkPlayable, final boolean real, final boolean effect,
            final Collection<Card> unavailable, final int reservedLife, final StringBuilder notes) {
        this.ai = ai;
        this.sa = sa;
        this.pool = ai.getManaPool();
        this.effect = effect;
        this.reservedLife = reservedLife;
        final Card host = sa.getHostCard();
        this.converge = host.hasConverge();
        final String[] pref = sa.getParamOrDefault("AIManaPref", host.getSVar("AIManaPref")).split(":");
        if (pref[0].length() == 1 && MagicColor.fromName(pref[0]) != 0) {
            wishColor = MagicColor.fromName(pref[0]);
            wishCount = pref.length > 1 ? Integer.parseInt(pref[1]) : 3;
        }
        if (host.getSVar("AIPreference").startsWith("ManaFrom")) {
            wishKind = TextUtil.split(host.getSVar("AIPreference"), '$')[1];
        } else if (!host.hasSVar("AIPreference")) {
            wishKind = sa.getParamOrDefault("AIManaPref", "");
        }
        // the spell is not paid for with a card of its own name
        board = new ManaSources(ai, sa, checkPlayable, real, effect, unavailable, reservedLife, "NotSameCard".equals(wishKind), notes);
        simple = board.simple;
        complex = board.complex;
        if (!"Snow".equals(wishKind) && !wishKind.startsWith("Treasure")) {
            wishKind = "";
        }
    }

    /**
     * Checks, plans or pays the cost.
     * @return the mana abilities of the plan, or null if the cost can't be paid
     */
    static List<SpellAbility> run(final Mode mode, final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
            final boolean checkPlayable, final boolean effect, final Collection<Card> unavailable,
            final List<Mana> floatingManaSpent, final Collection<Card> reservedTapped,
            final Collection<Card> reservedSacrificed, final int reservedLife) {
        if (sa.isOffering() && sa.getSacrificedAsOffering() == null || sa.isEmerge() && sa.getSacrificedAsEmerge() == null) {
            return null;
        }
        final Collection<Card> skip;
        if (reservedTapped.isEmpty() && reservedSacrificed.isEmpty()) {
            skip = unavailable;
        } else {
            skip = new HashSet<>(unavailable);
            skip.addAll(reservedTapped);
            skip.addAll(reservedSacrificed);
        }
        final ManaPlanner planner = new ManaPlanner(ai, sa, checkPlayable, mode == Mode.PAY, effect, skip, reservedLife, null);
        if (mode == Mode.PAY) {
            return planner.execute(cost);
        }
        final List<SpellAbility> result = planner.test(mode, cost, floatingManaSpent);
        CostPayment.handleOfferings(sa, true, result != null);
        return result;
    }

    private List<SpellAbility> test(final Mode mode, final ManaCostBeingPaid cost, final List<Mana> floatingManaSpent) {
        if (cost.isPaid()) {
            return new ArrayList<>();
        }
        scan(cost);
        if (mode == Mode.CHECK) {
            return check(cost) ? new ArrayList<>() : null;
        }
        final Plan plan = plan(cost);
        if (plan == null) {
            return null;
        }
        if (floatingManaSpent != null) {
            floatingManaSpent.addAll(plan.poolMana);
        }
        // a forecast of several payments reads from the cost memory what this one would tap and sacrifice
        for (final Step step : plan.steps) {
            final Option o = step.option;
            if (o.ma.getPayCosts().hasTapCost()) {
                AiCardMemory.rememberCard(ai, o.ma.getHostCard(), MemorySet.PAYS_TAP_COST);
            }
            if (o.fodder != null) {
                o.fodder.tapped.forEach(c -> AiCardMemory.rememberCard(ai, c, MemorySet.PAYS_TAP_COST));
                o.fodder.sacrificed.forEach(c -> AiCardMemory.rememberCard(ai, c, MemorySet.PAYS_SAC_COST));
            }
        }
        return plan.abilities();
    }

    /** How many colors the planned payment spends, for converge; 0 if the cost can't be paid. */
    static int colorsSpent(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai) {
        final ManaPlanner planner = new ManaPlanner(ai, sa, true, false, false, Collections.emptySet(), 0, null);
        int colors = cost.getColorsPaid();
        if (!cost.isPaid()) {
            planner.scan(cost);
            final Plan plan = planner.plan(cost);
            if (plan == null) {
                return 0;
            }
            colors |= plan.colors;
        }
        return Integer.bitCount(colors & COLORS);
    }

    /**
     * For a developer looking at a payment that seems wrong: what was left out and why, the options of the sources
     * with their prices, and the plan. With cards to avoid it adds the best plan without them and the first
     * preference in which the two plans differ.
     */
    static String explain(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final Collection<Card> avoid) {
        final StringBuilder text = new StringBuilder("Mana plan for " + sa.getHostCard() + ", cost " + cost);
        final ManaPlanner planner = new ManaPlanner(ai, sa, true, false, false, Collections.emptySet(), 0, text);
        planner.scan(cost);
        final Plan plan = planner.plan(cost);
        text.append("\n  sources:").append(planner.board).append("\n  plan: ").append(plan == null ? "none" : plan)
                .append(planner.capped ? " (the search stopped early, a better plan may exist)" : "");
        if (!avoid.isEmpty()) {
            final ManaPlanner other = new ManaPlanner(ai, sa, true, false, false, avoid, 0, null);
            other.scan(cost);
            final Plan without = other.plan(cost);
            text.append("\n  without ").append(avoid).append(": ").append(without == null ? "none" : without);
            for (int k = 0; k < WIDTH && plan != null && without != null; k++) {
                if (plan.total[k] != without.total[k]) {
                    text.append("\n  the plan is ").append(plan.total[k] < without.total[k] ? "better" : "worse").append(" in ")
                            .append(Preference.values()[k]).append(": ").append(plan.total[k]).append(" against ").append(without.total[k]);
                    break;
                }
            }
        }
        return text.toString();
    }

    /** The mana in the pool that this payment may spend. */
    private List<Mana> freePool() {
        final List<Mana> free = new ArrayList<>();
        final Map<Mana, Integer> reserved = new IdentityHashMap<>(RESERVED.get());
        for (final Mana m : pool) {
            if (reserved.merge(m, -1, Integer::sum) < 0) {
                free.add(m);
            }
        }
        return free;
    }

    /** Reads the pool, the sources and the life that may be spent from the game as it is now. */
    private void scan(final ManaCostBeingPaid cost) {
        poolMana.clear();
        poolMana.addAll(freePool());
        kept = Collections.emptySet();
        wishedTreasure = null;
        mortal = ai.canLoseLife() && !ai.cantLoseForZeroOrLessLife();
        final int budget = board.scan(cost);
        int lifeDemands = 0;
        for (final ManaCostShard shard : cost.getDistinctShards()) {
            if (paidWithLife(shard)) {
                lifeDemands += cost.getUnpaidShards(shard);
            }
        }
        lifeUnits = 0;
        while (lifeUnits < lifeDemands && 2 * (lifeUnits + 1) <= budget
                && ComputerUtilMana.canPayLifeForManaShard(ai, sa, 2 * (lifeUnits + 1) + reservedLife)) {
            lifeUnits++;
        }
    }

    /** Whether 2 life can pay the shard instead of mana. */
    private boolean paidWithLife(final ManaCostShard shard) {
        return shard.isPhyrexian() || shard.isBlack() && ai.hasKeyword("PayLifeInsteadOf:B");
    }

    private int accept(final ManaCostShard shard) {
        int mask = 0;
        for (final byte type : ManaAtom.MANATYPES) {
            if (pool.canPayForShardWithColor(shard, type)) {
                mask |= type;
            }
        }
        return mask;
    }

    private Demand colored(final int color) {
        return new Demand(Kind.COST, accept(ManaCostShard.valueOf(color)), false, false, false, null);
    }

    /** One way to read the cost as demands. The rank counts the asked colors that the reading does not pay with. */
    private record Reading(List<Demand> demands, int rank) {
    }

    /**
     * The ways to read the cost as demands, best rank first. With {@code wishes}, generic mana is also read as the
     * color the spell asks for, or as the colors a converge spell has not been paid with yet.
     */
    private List<Reading> readings(final ManaCostBeingPaid cost, final boolean wishes) {
        final List<Demand> fixed = new ArrayList<>();
        final Map<ManaCostShard, Integer> twoOrColor = new LinkedHashMap<>(0);
        int coloredX = 0;
        int generic = 0;
        int mono = 0;
        for (final ManaCostShard shard : cost.getDistinctShards()) {
            final int count = cost.getUnpaidShards(shard);
            if (shard.isOr2Generic()) {
                twoOrColor.put(shard, count);
            } else if (shard == ManaCostShard.COLORED_X) {
                coloredX += count;
            } else if (shard == ManaCostShard.GENERIC) {
                generic += count;
            } else {
                fixed.addAll(Collections.nCopies(count, new Demand(Kind.COST, accept(shard), shard.isSnow(), false, paidWithLife(shard), null)));
                if (shard.isMonoColor()) {
                    mono |= shard.getColorMask();
                }
            }
        }
        final Demand any = new Demand(Kind.COST, accept(ManaCostShard.GENERIC), false, true, false, null);
        List<List<Demand>> lists = new ArrayList<>();
        lists.add(fixed);
        // "two generic or one colored" is read both ways: of the equal shards, none to all of them as generic
        for (final Map.Entry<ManaCostShard, Integer> shards : twoOrColor.entrySet()) {
            final Demand color = colored(shards.getKey().getColorMask());
            final List<List<Demand>> next = new ArrayList<>();
            for (final List<Demand> list : lists) {
                for (int asGeneric = 0; asGeneric <= shards.getValue(); asGeneric++) {
                    final List<Demand> with = new ArrayList<>(list);
                    with.addAll(Collections.nCopies(2 * asGeneric, any));
                    with.addAll(Collections.nCopies(shards.getValue() - asGeneric, color));
                    next.add(with);
                }
            }
            lists = next;
        }
        if (coloredX > 0) {
            // each "X of a color not used yet" is read as each such color
            int unused = 0;
            for (final byte color : MagicColor.WUBRG) {
                if (ManaCostBeingPaid.canColoredXShardBePaidByColor(MagicColor.toShortString(color), cost.getXManaCostPaidByColor())) {
                    unused |= color;
                }
            }
            lists = withColors(lists, unused, coloredX);
        }
        final int asked = converge ? COLORS & ~cost.getColorsPaid() & ~mono : wishColor;
        final int most = wishes ? Math.min(generic, converge ? Integer.bitCount(asked) : wishCount) : 0;
        final List<Reading> result = new ArrayList<>();
        for (int size = most; size >= 0; size--) {
            // a converge spell reads that many generic mana as different colors, another spell as the one color it asks for
            final List<List<Demand>> colored = size == 0 || !converge ? lists : withColors(lists, asked, size);
            for (final List<Demand> list : colored) {
                final List<Demand> with = new ArrayList<>(list);
                if (!converge) {
                    with.addAll(Collections.nCopies(size, new Demand(Kind.COST, asked, false, false, false, null)));
                }
                with.addAll(Collections.nCopies(generic - size, any));
                result.add(new Reading(with, most - size));
            }
        }
        return result;
    }

    /** Each list with one more demand for each color of each choice of {@code size} of the colors. */
    private List<List<Demand>> withColors(final List<List<Demand>> lists, final int colors, final int size) {
        final List<List<Demand>> result = new ArrayList<>();
        for (int subset = 1; subset <= COLORS; subset++) {
            if ((subset & ~colors) != 0 || Integer.bitCount(subset) != size) {
                continue;
            }
            for (final List<Demand> list : lists) {
                final List<Demand> with = new ArrayList<>(list);
                for (final byte color : MagicColor.WUBRG) {
                    if ((subset & color) != 0) {
                        with.add(new Demand(Kind.COST, color, false, false, false, null));
                    }
                }
                result.add(with);
            }
        }
        return result;
    }

    private void addInputs(final Option filter, final List<Demand> rows, final Kind kind) {
        for (final ManaCostShard shard : filter.input) {
            rows.add(new Demand(kind, accept(shard), shard.isSnow(), false, false, filter));
        }
        rows.addAll(Collections.nCopies(filter.input.getGenericCost(),
                new Demand(kind, accept(ManaCostShard.GENERIC), false, true, false, filter)));
    }

    /** What it costs to pay the demand with the column, or null if the column can't pay it. */
    private long[] edge(final Column c, final Demand d) {
        switch (c.from) {
        case POOL:
            if (d.kind == Kind.COST) {
                return d.paidBy(c.unit) && c.mana.meetsManaRestrictions(sa)
                        && sa.allowsPayingWithShard(c.mana.getSourceCard(), c.mana.getColor()) ? (kept.contains(c.mana) ? LAST : FREE) : null;
            }
            // mana left in the pool can pay for a filter or for the next spell
            return d.kind != Kind.SPARE && d.paidBy(c.unit) && !c.mana.isRestricted() ? FREE : null;
        case STEP:
            // the pool is spent before a step still to come, except for mana that keeps the spell from being countered
            if (d.kind == Kind.COST) {
                return d.paidBy(c.unit) ? (c.option.rider ? SOONER : LATER) : null;
            }
            return d.kind == Kind.INPUT && c.option.input == null && d.paidBy(c.unit) ? LATER : null;
        case CHOSEN:
            // the option is paid for as a whole, whatever its mana is spent on
            return (d.kind == Kind.COST || d.kind == Kind.INPUT && c.option.input == null) && d.paidBy(c.unit) ? FREE : null;
        case ANY:
            return d.paidBy(c.unit) ? FREE : null;
        case SIMPLE:
            if (d.kind == Kind.HELD || d.kind == Kind.SPARE) {
                return d.paidBy(c.source.freeMask) ? FREE : null;
            }
            long[] best = null;
            for (final Option o : c.source.options) {
                if (d.paidBy(o.units[0]) && (best == null || priced && less(o.price, best))) {
                    best = priced ? o.price : FREE;
                }
            }
            return best;
        case IDLE:
            // a filter is counted on last, and by a held card after a spare color, because it still has to be paid for
            return (d.kind == Kind.HELD || d.kind == Kind.SPARE) && d.paidBy(c.unit)
                    ? (c.option == null ? FREE : d.kind == Kind.HELD ? LAST : LATER) : null;
        case LIFE:
            return d.kind == Kind.COST && d.lifeOk ? twoLife : null;
        default:
            return d.kind == Kind.SPARE ? NO_SPARE : null;
        }
    }

    /**
     * Pays every row with its own column at the lowest total price, or returns null if a row can't be paid.
     * @param cheapest false if any way to pay will do
     */
    private Assignment assign(final List<Demand> rows, final List<Column> columns, final boolean cheapest) {
        final int n = rows.size();
        final long[][][] prices = new long[n][][];
        for (int i = 0; i < n; i++) {
            // equal demands share a row of prices
            if (i > 0 && rows.get(i - 1) == rows.get(i)) {
                prices[i] = prices[i - 1];
                continue;
            }
            prices[i] = new long[columns.size()][];
            for (int j = 0; j < columns.size(); j++) {
                prices[i][j] = edge(columns.get(j), rows.get(i));
            }
        }
        final Assignment result = new Assignment();
        result.rows = rows;
        result.columns = columns;
        result.columnOfRow = cheapestMatching(prices, columns.size(), cheapest ? WIDTH : 0);
        if (result.columnOfRow == null) {
            return null;
        }
        for (int i = 0; i < n && cheapest; i++) {
            final long[] price = prices[i][result.columnOfRow[i]];
            for (int k = 0; k < WIDTH; k++) {
                result.total[k] += price[k];
            }
        }
        return result;
    }

    /**
     * The Hungarian method on prices that are compared line by line. It only adds, subtracts and compares them, so it
     * finds the matching whose total is lowest in that order.
     * @param prices for each row the price of each column, null where the column can't pay the row
     * @param allLines how many lines of the prices count; with 0 any complete matching is returned
     * @return the column of each row, or null if not every row gets its own column
     */
    static int[] cheapestMatching(final long[][][] prices, final int m, final int allLines) {
        final int n = prices.length;
        if (n > m) {
            return null;
        }
        // a line that is 0 in every price decides nothing, so only the other lines are worked with
        final int[] lines = new int[allLines];
        int width = 0;
        for (int k = 0; k < allLines; k++) {
            if (inUse(prices, k)) {
                lines[width++] = k;
            }
        }
        // u and v are the row and column potentials and reach the lowest reduced price of a path to each column, one line after another
        final long[] u = new long[(n + 1) * width];
        final long[] v = new long[(m + 1) * width];
        final long[] reach = new long[(m + 1) * width];
        final boolean[] reached = new boolean[m + 1];
        final boolean[] used = new boolean[m + 1];
        final int[] rowOf = new int[m + 1];
        final int[] way = new int[m + 1];
        final long[] reduced = new long[width];
        for (int i = 1; i <= n; i++) {
            rowOf[0] = i;
            int j0 = 0;
            Arrays.fill(reached, false);
            Arrays.fill(used, false);
            do {
                used[j0] = true;
                final int i0 = rowOf[j0];
                int j1 = -1;
                for (int j = 1; j <= m; j++) {
                    if (used[j]) {
                        continue;
                    }
                    final long[] price = prices[i0 - 1][j - 1];
                    if (price != null) {
                        for (int k = 0; k < width; k++) {
                            reduced[k] = price[lines[k]] - u[i0 * width + k] - v[j * width + k];
                        }
                        if (!reached[j] || compare(reduced, 0, reach, j * width, width) < 0) {
                            System.arraycopy(reduced, 0, reach, j * width, width);
                            way[j] = j0;
                            reached[j] = true;
                        }
                    }
                    if (reached[j] && (j1 < 0 || compare(reach, j * width, reach, j1 * width, width) < 0)) {
                        j1 = j;
                    }
                }
                if (j1 < 0) {
                    return null;
                }
                System.arraycopy(reach, j1 * width, reduced, 0, width);
                for (int j = 0; j <= m; j++) {
                    for (int k = 0; k < width && (used[j] || reached[j]); k++) {
                        if (used[j]) {
                            u[rowOf[j] * width + k] += reduced[k];
                            v[j * width + k] -= reduced[k];
                        } else {
                            reach[j * width + k] -= reduced[k];
                        }
                    }
                }
                j0 = j1;
            } while (rowOf[j0] != 0);
            do {
                final int j1 = way[j0];
                rowOf[j0] = rowOf[j1];
                j0 = j1;
            } while (j0 != 0);
        }
        final int[] columnOfRow = new int[n];
        for (int j = 1; j <= m; j++) {
            if (rowOf[j] != 0) {
                columnOfRow[rowOf[j] - 1] = j - 1;
            }
        }
        return columnOfRow;
    }

    private static boolean inUse(final long[][][] prices, final int line) {
        long[] last = null;
        for (int i = 0; i < prices.length; i++) {
            // equal demands share a row
            if (i > 0 && prices[i] == prices[i - 1]) {
                continue;
            }
            for (final long[] price : prices[i]) {
                if (price != null && price != last && price[line] != 0) {
                    return true;
                }
                last = price;
            }
        }
        return false;
    }

    private static Column poolColumn(final Mana m) {
        return new Column(From.POOL, m.getColor() | (m.isSnow() ? SNOW : 0)
                | (m.isRestricted() && m.getManaAbility().getManaRestrictions().contains("CantPayGenericCosts") ? NO_GENERIC : 0),
                null, null, 0, m);
    }

    private void addFixedColumns(final List<Column> columns) {
        for (final Mana m : poolMana) {
            columns.add(poolColumn(m));
        }
        for (int i = 0; i < lifeUnits; i++) {
            columns.add(new Column(From.LIFE, 0, null, null, 0, null));
        }
    }

    /**
     * Pays the rows with the chosen options of the complex sources, the simple sources and the pool.
     * @param held the demands of the cards to keep castable, which only untapped sources pay, or null
     * @param cheapest whether the price counts; if it does, each color should also keep an untapped source
     */
    private Assignment leaf(final List<Demand> cost, final Option[] chosen, final List<Demand> held, final boolean cheapest) {
        final List<Demand> rows = new ArrayList<>(cost);
        final List<Column> columns = new ArrayList<>();
        addFixedColumns(columns);
        final Assignment paid = new Assignment();
        for (int i = 0; i < complex.size(); i++) {
            final Option o = chosen[i];
            if (o != null) {
                for (int k = 0; k < o.units.length; k++) {
                    columns.add(new Column(From.CHOSEN, o.units[k], o.source, o, k, null));
                }
                if (o.input != null) {
                    addInputs(o, rows, Kind.INPUT);
                }
                for (int k = 0; k < WIDTH && cheapest; k++) {
                    paid.total[k] += o.price[k];
                }
            } else if (cheapest) {
                final Option filter = idleFilter(complex.get(i));
                for (final int unit : idleUnits(complex.get(i))) {
                    columns.add(new Column(From.IDLE, unit, complex.get(i), filter, 0, null));
                }
            }
        }
        for (final Source s : simple) {
            columns.add(new Column(From.SIMPLE, 0, s, null, 0, null));
        }
        if (held != null) {
            rows.addAll(held);
        }
        if (cheapest) {
            int colors = 0;
            for (final Source s : simple) {
                colors |= s.freeMask;
            }
            for (final Source s : complex) {
                colors |= s.freeMask;
            }
            for (final byte color : MagicColor.WUBRG) {
                if ((colors & color) != 0) {
                    rows.add(new Demand(Kind.SPARE, color, false, false, false, null));
                    columns.add(new Column(From.DUMMY, 0, null, null, 0, null));
                }
            }
        }
        final Assignment result = assign(rows, columns, cheapest);
        if (result == null || held != null && !idleFiltersPaid(result)) {
            return null;
        }
        for (int k = 0; k < WIDTH; k++) {
            result.total[k] += paid.total[k];
        }
        result.chosen = chosen.clone();
        return result;
    }

    /** The widest filter option of an untapped source, or null if it adds mana without one. */
    private static Option idleFilter(final Source s) {
        Option filter = null;
        for (final Option o : s.options) {
            if (o.loss != 0) {
                continue;
            }
            if (o.input == null) {
                return null;
            }
            if (filter == null || o.units.length - o.inputSize() > filter.units.length - filter.inputSize()) {
                filter = o;
            }
        }
        return filter;
    }

    /** Whether the mana left over can still pay for the untapped filters that the held cards count on. */
    private static boolean idleFiltersPaid(final Assignment a) {
        final Set<Option> filters = new HashSet<>();
        final boolean[] taken = new boolean[a.columns.size()];
        for (int row = 0; row < a.rows.size(); row++) {
            final Column c = a.columns.get(a.columnOfRow[row]);
            taken[a.columnOfRow[row]] = true;
            if (c.from == From.IDLE && c.option != null && a.rows.get(row).kind == Kind.HELD) {
                filters.add(c.option);
            }
        }
        int owed = 0;
        for (final Option filter : filters) {
            owed += filter.inputSize();
        }
        for (int j = 0; j < taken.length && owed > 0; j++) {
            final Column c = a.columns.get(j);
            if (!taken[j] && (c.from == From.POOL || c.from == From.SIMPLE || c.from == From.IDLE && c.option == null)) {
                owed--;
            }
        }
        return owed <= 0;
    }

    /**
     * The mana an untapped source still offers later, as a rough guess: each unit takes any type that one of the
     * source's widest options gives it, and a filter counts for what it adds beyond its own cost.
     */
    private static int[] idleUnits(final Source s) {
        int[] best = new int[0];
        for (final Option o : s.options) {
            if (o.loss != 0) {
                continue;
            }
            int[] units = o.units;
            if (o.input != null) {
                int any = 0;
                for (final int unit : o.units) {
                    any |= unit;
                }
                units = new int[Math.max(0, o.units.length - o.inputSize())];
                Arrays.fill(units, any);
            }
            if (units.length > best.length) {
                best = units.clone();
            } else if (units.length == best.length) {
                for (int k = 0; k < units.length; k++) {
                    best[k] |= units[k];
                }
            }
        }
        return best;
    }

    /** The most mana the source could add, each unit with every type one of its options gives it. */
    private static int[] anyUnits(final Source s) {
        int[] best = new int[0];
        for (final Option o : s.options) {
            if (o.units.length > best.length) {
                final int[] wider = Arrays.copyOf(o.units, o.units.length);
                for (int k = 0; k < best.length; k++) {
                    wider[k] = either(best[k], o.units[k]);
                }
                best = wider;
            } else {
                for (int k = 0; k < o.units.length; k++) {
                    best[k] = either(best[k], o.units[k]);
                }
            }
        }
        return best;
    }

    private static int either(final int a, final int b) {
        final int limits = NO_GENERIC | NO_INPUT;
        return (a | b) & ~limits | a & b & limits;
    }

    /**
     * Whether the rows could be paid if every complex source from index {@code from} on added the most it can and no
     * filter there had a cost. Nothing is payable if this is not.
     */
    private boolean relaxed(final List<Demand> demands, final Option[] chosen, final int from) {
        final List<Demand> rows = new ArrayList<>(demands);
        final List<Column> columns = new ArrayList<>();
        addFixedColumns(columns);
        for (int i = 0; i < complex.size(); i++) {
            if (i >= from) {
                for (final int unit : anyUnits(complex.get(i))) {
                    columns.add(new Column(From.ANY, unit, complex.get(i), null, 0, null));
                }
            } else if (chosen[i] != null) {
                final Option o = chosen[i];
                for (int k = 0; k < o.units.length; k++) {
                    columns.add(new Column(From.CHOSEN, o.units[k], o.source, o, k, null));
                }
                if (o.input != null) {
                    addInputs(o, rows, Kind.INPUT);
                }
            }
        }
        for (final Source s : simple) {
            columns.add(new Column(From.ANY, anyUnits(s)[0], s, null, 0, null));
        }
        return assign(rows, columns, false) != null;
    }

    private boolean check(final ManaCostBeingPaid cost) {
        priced = false;
        sortAlike();
        for (final Reading reading : readings(cost, false)) {
            if (feasible(reading.demands) != null) {
                return true;
            }
        }
        return false;
    }

    /** A choice of options that pays the demands, or null. */
    private Option[] feasible(final List<Demand> demands) {
        if (!relaxed(demands, new Option[complex.size()], 0)) {
            return null;
        }
        final Search search = new Search(demands, null, false);
        return search.run(0, FREE) ? search.chosen : null;
    }

    /**
     * Everything a search reads from an option, apart from which source it belongs to. Options with the same key can
     * stand in for each other, and every shortcut of the search rests on that alone. So a new field of an option
     * that changes what a plan can pay, or what it costs, has to be added here.
     */
    private String key(final Option o, final Set<Card> used) {
        final StringBuilder key = new StringBuilder(Arrays.toString(o.units)).append(o.input);
        if (board.clashes) {
            // two sources can't both be used if one's cost takes the other's card
            key.append(o.uses).append(used.contains(o.source.host) ? o.source.host.getId() : -1);
        }
        if (priced) {
            // a check needs no more than the above; a plan also depends on what the option loses and costs
            final long[] price = o.price.clone();
            price[Preference.ORDER.ordinal()] = 0;
            key.append(o.life).append('/').append(o.loss).append(Arrays.toString(price));
        }
        return key.toString();
    }

    /** Gives the options and the complex sources their keys, and puts sources that are alike next to each other. */
    private void sortAlike() {
        final Set<Card> used = new HashSet<>();
        for (final Source s : complex) {
            for (final Option o : s.options) {
                if (o.uses != null) {
                    used.addAll(o.uses);
                }
            }
        }
        for (final Source s : complex) {
            final StringBuilder keys = new StringBuilder();
            for (final Option o : s.options) {
                o.key = key(o, used);
                keys.append(o.key).append('|');
            }
            s.key = keys.toString();
        }
        complex.sort(Comparator.comparing((Source s) -> s.key).thenComparingInt(s -> s.index));
    }

    /** Whether the option taps a card that an option chosen before it uses, or the other way round. */
    private static boolean clash(final Option[] chosen, final int i, final Option o) {
        for (int j = 0; j < i; j++) {
            final Option c = chosen[j];
            if (c == null) {
                continue;
            }
            if (c.uses != null && c.uses.contains(o.source.host)
                    || o.uses != null && (o.uses.contains(c.source.host) || c.uses != null && !Collections.disjoint(o.uses, c.uses))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tries which option of each complex source to use, if any. Without prices it stops at the first choice that
     * pays; with prices it keeps the cheapest. Its shortcuts, all in {@link #run}:
     * of sources with the same key only one order of their options is tried, and a branch that can't pay or can't
     * get cheaper is cut.
     */
    private final class Search {
        final List<Demand> demands;
        final List<Demand> held;
        final boolean cheapest;
        final Option[] chosen = new Option[complex.size()];
        final int[] picked = new int[complex.size()];
        Assignment best;
        int leaves;

        Search(final List<Demand> demands, final List<Demand> held, final boolean cheapest) {
            this.demands = demands;
            this.held = held;
            this.cheapest = cheapest;
        }

        /**
         * Tries the sources from index {@code i} on.
         * @param spent the price of the options chosen so far
         * @return true when a search for any payment has found one
         */
        boolean run(final int i, final long[] spent) {
            if (leaves >= (cheapest ? LEAF_CAP : CHECK_LEAF_CAP)) {
                capped = true;
                return false;
            }
            if (i == complex.size()) {
                leaves++;
                final Assignment a = leaf(demands, chosen, held, cheapest);
                if (a != null && (best == null || less(a.total, best.total))) {
                    best = a;
                }
                return a != null && !cheapest;
            }
            // once the first try has failed, a branch that can't pay even with the best of the sources left is cut
            if (!cheapest && leaves > 0 && !relaxed(demands, chosen, i)) {
                return false;
            }
            final Source s = complex.get(i);
            final int unused = s.options.size();
            // of sources that are alike, a later one takes no earlier option than the one before it; unused counts as the last
            final int first = i > 0 && s.key.equals(complex.get(i - 1).key) ? picked[i - 1] : 0;
            chosen[i] = null;
            picked[i] = unused;
            // the cheapest plan is often one that leaves the source alone
            if (cheapest) {
                run(i + 1, spent);
            }
            for (int k = first; k < unused; k++) {
                final Option o = s.options.get(k);
                final long[] with = cheapest ? sum(spent, o.price) : spent;
                // no price is below zero, so a choice that already costs as much as the best plan can't beat it
                if (board.clashes && clash(chosen, i, o) || cheapest && best != null && !less(with, best.total)) {
                    continue;
                }
                chosen[i] = o;
                picked[i] = k;
                if (run(i + 1, with)) {
                    return true;
                }
            }
            chosen[i] = null;
            picked[i] = unused;
            // more mana never hurts a payment, unless the source needs mana or another card for it
            return !cheapest && (board.clashes || s.options.stream().anyMatch(o -> o.input != null)) && run(i + 1, spent);
        }
    }

    /** What the given point of life that this payment spends costs: more the less life it leaves. */
    private int pointCost(final int point) {
        if (!mortal) {
            return LIFE_POINT;
        }
        final int left = Math.max(1, ai.getLife() - reservedLife - point);
        return Math.max(LIFE_POINT, LIFE_AT_STAKE / left);
    }

    /**
     * The best plan. The assignment needs one price for every point of life, but each further point costs more.
     * So the plan is first made at the price of the first point; if it spends more points, it is made again at the
     * price of each later point, and the plans are compared by what their life really costs.
     */
    private Plan plan(final ManaCostBeingPaid cost) {
        Plan best = planAt(cost, pointCost(1));
        if (best == null || best.life < 2) {
            return best;
        }
        final int most = best.life;
        for (int point = 2; point <= most; point++) {
            if (pointCost(point) > pointCost(point - 1)) {
                final Plan other = planAt(cost, pointCost(point));
                if (other != null && less(other.total, best.total)) {
                    best = other;
                }
            }
        }
        return best;
    }

    private Plan planAt(final ManaCostBeingPaid cost, final int price) {
        lifePrice = price;
        twoLife = only(Preference.LOSS, 2L * price);
        priced = true;
        setPrices();
        sortAlike();
        Assignment best = null;
        for (final Reading reading : readings(cost, true)) {
            if (best != null && reading.rank > best.total[Preference.ASKED_COLORS.ordinal()]) {
                break;
            }
            final Option[] seed = feasible(reading.demands);
            if (seed == null) {
                continue;
            }
            final Assignment a = optimize(reading.demands, seed);
            a.total[Preference.ASKED_COLORS.ordinal()] = reading.rank;
            if (best == null || less(a.total, best.total)) {
                best = a;
            }
        }
        if (best == null) {
            return null;
        }
        final Plan plan = toPlan(best);
        for (int point = 1; point <= plan.life; point++) {
            plan.total[Preference.LOSS.ordinal()] += pointCost(point) - lifePrice;
        }
        return plan;
    }

    private Assignment optimize(final List<Demand> demands, final Option[] seed) {
        // the choice the check found is the first plan to beat
        final Search search = new Search(demands, null, true);
        search.best = leaf(demands, seed, null, true);
        search.run(0, FREE);
        Assignment best = search.best;

        // a plan that keeps cards in hand castable is tried on its own, because only untapped sources pay for them
        final List<Card> hand = new ArrayList<>();
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            if (c != sa.getHostCard() && !c.isLand() && c.getManaCost() != null && c.getCMC() > 0 && !c.getManaCost().isNoCost()
                    && !sa.isManaAbility()) {
                hand.add(c);
            }
        }
        best.total[Preference.HELD_CARDS.ordinal()] = hand.size();
        // the estimate may be too high: the most expensive card is dropped until a plan is found, within one limit of leaves
        int leaves = 0;
        for (final List<List<Demand>> keepable = keepable(demands, hand); !keepable.isEmpty(); keepable.remove(keepable.size() - 1)) {
            final List<Demand> held = new ArrayList<>();
            keepable.forEach(held::addAll);
            final Search keeping = new Search(demands, held, true);
            keeping.best = leaf(demands, best.chosen, held, true);
            keeping.leaves = leaves;
            keeping.run(0, FREE);
            leaves = keeping.leaves;
            if (keeping.best != null) {
                keeping.best.total[Preference.HELD_CARDS.ordinal()] = hand.size() - keepable.size();
                return less(keeping.best.total, best.total) ? keeping.best : best;
            }
        }
        return best;
    }

    /** The demands of each card in hand that the sources could pay for together with this cost, cheapest cards first. */
    private List<List<Demand>> keepable(final List<Demand> cost, final List<Card> hand) {
        hand.sort(Comparator.comparingInt(Card::getCMC));
        final List<List<Demand>> kept = new ArrayList<>();
        final List<Demand> all = new ArrayList<>(cost);
        for (final Card c : hand) {
            final List<Demand> card = new ArrayList<>();
            for (final ManaCostShard shard : c.getManaCost()) {
                if (shard != ManaCostShard.X) {
                    card.add(new Demand(Kind.HELD, accept(shard.isOr2Generic() || shard.isPhyrexian()
                            ? ManaCostShard.valueOf(shard.getColorMask()) : shard), shard.isSnow(), false, false, null));
                }
            }
            card.addAll(Collections.nCopies(c.getManaCost().getGenericCost(), new Demand(Kind.HELD, TYPES, false, false, false, null)));
            if (all.size() - cost.size() + card.size() > 12) {
                break;
            }
            all.addAll(card);
            if (relaxed(all, new Option[complex.size()], 0)) {
                kept.add(card);
            } else {
                all.subList(all.size() - card.size(), all.size()).clear();
            }
        }
        return kept;
    }

    /** Gives every option its price: one number for each {@link Preference} that depends on the option alone. */
    private void setPrices() {
        final PhaseHandler ph = ai.getGame().getPhaseHandler();
        final boolean myTurn = ph.isPlayerTurn(ai);
        final boolean canStillAttack = myTurn && ph.getPhase() != null && ph.getPhase().isBefore(PhaseType.COMBAT_DECLARE_ATTACKERS);
        final boolean canStillBlock = myTurn || ph.getPhase() == null || ph.getPhase().isBefore(PhaseType.COMBAT_DECLARE_BLOCKERS)
                || ph.getPhase() == PhaseType.COMBAT_DECLARE_BLOCKERS;
        for (final List<Source> list : Arrays.asList(simple, complex)) {
            for (final Source s : list) {
                final int utility = utility(s.host, canStillAttack, canStillBlock);
                final boolean asked = !wishKind.isEmpty() && wished(s.host);
                // tapping a source gives up the most mana it makes without a loss, whichever option is used
                int capacity = 1;
                int colors = 0;
                for (final Option o : s.options) {
                    if (o.loss == 0 && o.life == 0) {
                        capacity = Math.max(capacity, o.units.length - o.inputSize());
                    }
                    for (final int unit : o.units) {
                        colors |= unit & COLORS;
                    }
                }
                for (final Option o : s.options) {
                    int tapped = utility;
                    if (o.uses != null) {
                        for (final Card used : o.uses) {
                            tapped += utility(used, canStillAttack, canStillBlock);
                        }
                    }
                    final boolean free = o.loss == 0 && o.life == 0;
                    o.price = new long[WIDTH];
                    // a source the spell asks for is used as if it lost nothing but life
                    o.price[Preference.LOSS.ordinal()] = (asked ? 0 : o.loss) + lifePrice * o.life;
                    o.price[Preference.ASKED_SOURCES.ordinal()] = wishKind.isEmpty() || asked ? 0 : 1;
                    o.price[Preference.UTILITY.ordinal()] = tapped;
                    o.price[Preference.WASTE.ordinal()] = Math.max(0, Math.max(free ? capacity : 0, o.units.length) - o.inputSize());
                    o.price[Preference.SOURCES.ordinal()] = 1;
                    o.price[Preference.UNCOUNTERABLE.ordinal()] = o.rider ? 0 : 1;
                    o.price[Preference.FLEXIBILITY.ordinal()] = Integer.bitCount(colors);
                    o.price[Preference.ORDER.ordinal()] = s.index;
                }
            }
        }
    }

    /** Whether the card is a source of the kind the spell asks to be paid with. */
    private boolean wished(final Card card) {
        if ("Snow".equals(wishKind)) {
            return card.isSnow();
        }
        if (!card.getType().hasSubtype("Treasure")) {
            return !wishKind.startsWith("Treasure");
        }
        if ("TreasureMax".equals(wishKind)) {
            return true;
        }
        // one Treasure is enough
        if (wishedTreasure == null) {
            for (final SpellAbility paid : sa.getPayingManaAbilities()) {
                if (paid.getHostCard() != null && paid.getHostCard().getType().hasSubtype("Treasure")) {
                    wishedTreasure = paid.getHostCard();
                }
            }
            if (wishedTreasure == null) {
                wishedTreasure = card;
            }
        }
        return card == wishedTreasure;
    }

    /** What tapping the card gives up besides its mana: an attack, a block, its other abilities. */
    private int utility(final Card card, final boolean canStillAttack, final boolean canStillBlock) {
        int score = 0;
        for (final SpellAbility ability : card.getSpellAbilities()) {
            if (ability.isManaAbility() || ability.isTrigger()) {
                continue;
            }
            ability.setActivatingPlayer(card.getController());
            if (ability.isPossible() && (!"ExiledWith".equals(ability.getParam("Defined")) || card.hasExiledCard())) {
                score += 13;
            }
        }
        if (card.isCreature() && card.isInPlay()) {
            final boolean attack = canStillAttack && CombatUtil.canAttack(card);
            final boolean block = canStillBlock && CombatUtil.canBlock(card);
            if (attack) {
                score += 13;
            }
            if (block) {
                score += 13;
            }
            if (attack || block) {
                score += ComputerUtilCard.evaluateCreature(card) / 10;
            }
        }
        for (final SpellAbility ma : card.getManaAbilities()) {
            if (ma.getPayCosts().hasTapCost() && !card.canUntap(ai, true)) {
                score += 10;
                break;
            }
        }
        return score;
    }

    private Plan toPlan(final Assignment a) {
        final Plan plan = new Plan();
        plan.total = a.total;
        final List<Step> steps = new ArrayList<>();
        final Step[] ofChosen = new Step[complex.size()];
        plan.keptMana.addAll(poolMana);
        for (int row = 0; row < a.rows.size(); row++) {
            final Demand d = a.rows.get(row);
            if (d.kind != Kind.COST && d.kind != Kind.INPUT) {
                continue;
            }
            final Column c = a.columns.get(a.columnOfRow[row]);
            if (c.from == From.POOL) {
                plan.keptMana.remove(c.mana);
            }
            if (d.kind == Kind.COST && c.from != From.LIFE) {
                plan.colors |= c.from == From.POOL ? c.mana.getColor()
                        : typeFor(c.from == From.SIMPLE ? simpleOption(c.source, d).units[0] : c.unit, d);
            }
            switch (c.from) {
            case POOL:
                if (d.kind == Kind.COST) {
                    plan.poolMana.add(c.mana);
                }
                break;
            case LIFE:
                plan.lifePayments++;
                break;
            case SIMPLE:
                final Step step = new Step(simpleOption(c.source, d));
                step.pays[0] = d;
                steps.add(step);
                break;
            case CHOSEN:
                final int i = complex.indexOf(c.source);
                if (ofChosen[i] == null) {
                    ofChosen[i] = new Step(c.option);
                    steps.add(ofChosen[i]);
                }
                ofChosen[i].pays[c.unitIndex] = d;
                break;
            default:
                break;
            }
        }
        // a source whose amount depends on the board goes first, sources that lose something or use another card go last
        steps.sort(Comparator.comparingInt((Step s) -> s.option.variable ? 0
                : s.option.loss > 0 || s.option.life > 0 || s.option.uses != null ? 2 : 1).thenComparingInt(s -> freedom(s)));
        // the mana a filter costs is made right before the filter is activated
        for (final Step s : steps) {
            if (s.option.input == null) {
                continue;
            }
            for (final Step feeder : steps) {
                if (feeder.option.input == null && !plan.steps.contains(feeder)
                        && Arrays.stream(feeder.pays).anyMatch(d -> d != null && d.owner == s.option)) {
                    plan.steps.add(feeder);
                }
            }
            plan.steps.add(s);
        }
        for (final Step s : steps) {
            if (!plan.steps.contains(s)) {
                plan.steps.add(s);
            }
        }
        plan.life = 2 * plan.lifePayments;
        for (final Step s : plan.steps) {
            plan.life += s.option.life;
        }
        return plan;
    }

    /** The cheapest option of a simple source that pays the demand. */
    private static Option simpleOption(final Source source, final Demand d) {
        Option best = null;
        for (final Option o : source.options) {
            if (d.paidBy(o.units[0]) && (best == null || less(o.price, best.price))) {
                best = o;
            }
        }
        return best;
    }

    private static int freedom(final Step s) {
        int min = 7;
        for (final Demand d : s.pays) {
            if (d != null) {
                min = Math.min(min, Integer.bitCount(d.accept));
            }
        }
        return min;
    }

    /**
     * Makes a plan and carries it out. Before each step it works out again how the pool and the steps left pay what
     * is left of the cost. When they no longer do, because an ability made other mana than planned or could not be
     * activated, it reads the game again and plans the rest from what is there.
     */
    private List<SpellAbility> execute(final ManaCostBeingPaid cost) {
        final List<SpellAbility> paid = new ArrayList<>();
        List<Step> steps = null;
        int lifePayments = 0;
        for (int plans = 0; !cost.isPaid();) {
            if (steps == null) {
                if (plans++ > MAX_REPLANS) {
                    break;
                }
                scan(cost);
                final Plan plan = plan(cost);
                if (plan == null) {
                    break;
                }
                steps = plan.steps;
                lifePayments = plan.lifePayments;
                kept = plan.keptMana;
            }
            final Assignment state = state(cost, steps, lifePayments, null);
            if (state != null && payFromPool(cost, state, steps, lifePayments)) {
                continue;
            }
            if (state != null && lifePayments > 0) {
                final ManaCostBeingPaid after = new ManaCostBeingPaid(cost);
                if (payLife(after, false) && state(after, steps, lifePayments - 1, null) != null && payLife(cost, true)) {
                    lifePayments--;
                    continue;
                }
            }
            if (state == null || steps.isEmpty()) {
                steps = null;
                continue;
            }
            final Step step = steps.remove(0);
            if (!activate(step, state)) {
                board.excluded.add(step.option.ma);
                steps = null;
                continue;
            }
            paid.add(step.option.ma);
            sa.getPayingManaAbilities().add(step.option.ma);
        }
        CostPayment.handleOfferings(sa, false, cost.isPaid());
        if (!cost.isPaid()) {
            System.out.println("ManaPlanner: cost was not paid for " + sa + " (" + sa.getHostCard().getName() + "), left " + cost
                    + ", sources:" + board);
            pool.refundMana(sa.getPayingMana());
            sa.setSkip(true);
            return null;
        }
        return paid;
    }

    /** Pays one mana of the cost from the pool, if the plan says so and the rest can still be paid after it. */
    private boolean payFromPool(final ManaCostBeingPaid cost, final Assignment state, final List<Step> steps, final int lifePayments) {
        for (int row = 0; row < state.rows.size(); row++) {
            final Column c = state.columns.get(state.columnOfRow[row]);
            if (state.rows.get(row).kind != Kind.COST || c.from != From.POOL || !cost.isNeeded(c.mana, pool)) {
                continue;
            }
            // the engine picks the shard a mana pays, so the payment is tried on a copy of the cost first
            final ManaCostBeingPaid after = new ManaCostBeingPaid(cost);
            after.payMana(c.mana, pool);
            if (state(after, steps, lifePayments, c.mana) != null) {
                if (pool.tryPayCostWithMana(sa, cost, c.mana, false)) {
                    sa.getPayingMana().add(c.mana);
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    /** Pays one shard of the cost with 2 life; with {@code really} false it only changes the cost. */
    private boolean payLife(final ManaCostBeingPaid cost, final boolean really) {
        if (!ComputerUtilMana.canPayLifeForManaShard(ai, sa, 2)) {
            return false;
        }
        if (cost.containsPhyrexianMana()) {
            if (!cost.payPhyrexian()) {
                return false;
            }
            if (really) {
                sa.setSpendPhyrexianMana(true);
            }
        } else if (ai.hasKeyword("PayLifeInsteadOf:B") && cost.getUnpaidShards(ManaCostShard.BLACK) > 0) {
            cost.decreaseShard(ManaCostShard.BLACK, 1);
        } else {
            return false;
        }
        if (really) {
            ai.payLife(2, sa, false);
        }
        return true;
    }

    /** How the pool and the steps not yet taken pay what is left of the cost, or null if they no longer do. */
    private Assignment state(final ManaCostBeingPaid cost, final List<Step> steps, final int lifePayments, final Mana without) {
        final List<Column> columns = new ArrayList<>();
        boolean skipped = without == null;
        for (final Mana m : freePool()) {
            // the pool can hold the same mana object twice
            if (!skipped && m == without) {
                skipped = true;
                continue;
            }
            columns.add(poolColumn(m));
        }
        for (int i = 0; i < lifePayments; i++) {
            columns.add(new Column(From.LIFE, 0, null, null, 0, null));
        }
        final List<Demand> inputs = new ArrayList<>();
        for (final Step s : steps) {
            final Option o = s.option;
            if (!o.ma.canPlay()) {
                return null;
            }
            for (int k = 0; k < o.units.length; k++) {
                columns.add(new Column(From.STEP, o.units[k], o.source, o, k, null));
            }
            if (o.input != null) {
                // the mana for the filter that is activated next has to be in the pool already
                addInputs(o, inputs, s == steps.get(0) ? Kind.DUE : Kind.INPUT);
            }
        }
        for (final Reading reading : readings(cost, true)) {
            final List<Demand> rows = new ArrayList<>(reading.demands);
            rows.addAll(inputs);
            final Assignment a = assign(rows, columns, true);
            if (a != null) {
                return a;
            }
        }
        return null;
    }

    /** Activates the step's ability for the mana that the payment needs from it now. */
    private boolean activate(final Step step, final Assignment state) {
        final Option o = step.option;
        final SpellAbility ma = o.ma;
        final Map<Mana, Integer> reserved = RESERVED.get();
        Arrays.fill(step.pays, null);
        for (int row = 0; row < state.rows.size(); row++) {
            final Column c = state.columns.get(state.columnOfRow[row]);
            if (c.from == From.STEP && c.option == o) {
                step.pays[c.unitIndex] = state.rows.get(row);
            } else if (o.input != null && c.from == From.POOL && state.rows.get(row).kind != Kind.DUE) {
                // the filter's own cost only takes the mana meant for it
                reserved.merge(c.mana, 1, Integer::sum);
            }
        }
        final AbilityManaPart mp = ComputerUtilMana.activeManaPart(ma).getManaPart();
        ma.setActivatingPlayer(ai);
        if (o.counters >= 0) {
            ma.setXManaCostPaid(o.counters);
        }
        if (o.express != null) {
            mp.setExpressChoice(o.express);
        } else if (o.pick) {
            final int own = o.own >= 0 ? o.own : o.units.length;
            final StringBuilder choice = new StringBuilder();
            for (int k = 0; k < own; k++) {
                choice.append(k == 0 ? "" : " ").append(MagicColor.toShortString(typeFor(o.units[k], step.pays[k])));
            }
            mp.setExpressChoice(choice.toString());
        }
        if (ma.getPayCosts().hasTapCost()) {
            AiCardMemory.rememberCard(ai, ma.getHostCard(), MemorySet.PAYS_TAP_COST);
        }
        final AiCostDecision decision = new AiCostDecision(ai, ma, effect, true);
        boolean paid = o.fodder == null || o.fodder.intact();
        if (paid && o.fodder != null) {
            decision.payAsDecided(o.fodder.decisions);
        }
        try {
            paid = paid && new CostPayment(ma.getPayCosts(), ma).payComputerCosts(decision);
        } finally {
            reserved.clear();
        }
        if (!paid) {
            ma.setXManaCostPaid(null);
            mp.clearExpressChoice();
            return false;
        }
        ManaCostShard shard = ManaCostShard.GENERIC;
        if (o.triggerColor != 0) {
            shard = ManaCostShard.valueOf(o.triggerColor);
        } else if (o.triggerUnit >= 0) {
            shard = ManaCostShard.valueOf(typeFor(o.units[o.triggerUnit], step.pays[o.triggerUnit]));
        } else if (step.pays.length > 0 && step.pays[step.pays.length - 1] != null) {
            final int accept = step.pays[step.pays.length - 1].accept & COLORS;
            if (accept != 0 && accept != COLORS) {
                shard = ManaCostShard.valueOf((byte) Integer.lowestOneBit(accept));
            }
        }
        if (ai.getController() instanceof PlayerControllerAi aic) {
            aic.runPayingShard(shard, () -> ai.getGame().getStack().addAndUnfreeze(ma));
        } else {
            ai.getGame().getStack().addAndUnfreeze(ma);
        }
        return true;
    }

    /** The type a unit is made as: one that pays its demand. */
    private static byte typeFor(final int unit, final Demand d) {
        int types = unit & TYPES;
        if (d != null && (types & d.accept) != 0) {
            types &= d.accept;
        }
        final int colors = types & COLORS;
        return (byte) Integer.lowestOneBit(colors != 0 ? colors : types);
    }
}

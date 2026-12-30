package forge.ai;

import forge.ai.AiCardMemory.MemorySet;
import forge.ai.ability.AnimateAi;
import forge.ai.simulation.ComboCatalog;
import forge.ai.simulation.ComboPlan;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.GameActionUtil;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.card.CardUtil;
import forge.game.card.CounterEnumType;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostDiscard;
import forge.game.cost.CostExile;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayEnergy;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostPayment;
import forge.game.cost.CostRemoveCounter;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTap;
import forge.game.cost.CostTapType;
import forge.game.cost.CostUntap;
import forge.game.cost.PaymentDecision;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.replacement.ReplacementEffect;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import org.apache.commons.lang3.StringUtils;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * The mana abilities a player can use to pay for one spell or ability.
 * <p>
 * Each card with usable mana abilities becomes a source. Each way to activate one of its abilities becomes an option:
 * the mana it adds as units (each a mask of the mana types it can be, with flags), what it loses, and for a filter
 * the mana it costs. An ability that can be activated again gets a source for each activation.
 */
final class ManaSources {

    static final int COLORS = MagicColor.ALL_COLORS;
    static final int TYPES = COLORS | ManaAtom.COLORLESS;
    static final int SNOW = 1 << 6;
    static final int NO_GENERIC = 1 << 7;
    /** Restricted mana, which does not pay for a mana ability. */
    static final int NO_INPUT = 1 << 8;


    private static final int MAX_REPEATS = 8;
    private static final int MAX_CHOICES = 4;

    /** One way to activate one mana ability. */
    static final class Option implements Cloneable {
        Source source;
        final SpellAbility ma;
        int[] units;
        /** The assignment picks the type of each unit: any-color, combination and reflected mana. */
        boolean pick;
        String express;
        int counters = -1;
        /** The unit an any-color trigger adds, whose color the assignment picks, or -1. */
        int triggerUnit = -1;
        byte triggerColor;
        /** How many of the units the ability itself adds; triggers add the rest. */
        int own = -1;
        ManaCost input;
        int life;
        /** The other cards that the ability's cost takes and that then can't make mana themselves, or null. */
        List<Card> uses;
        Fodder fodder;
        /** What the option loses besides life, in the points of {@link ManaPlanner}. */
        int loss;
        boolean rider;
        boolean variable;
        /** One number for each {@link ManaPlanner.Preference}, and what tells options apart in a search; the planner sets them. */
        long[] price;
        String key;

        Option(final Source source, final SpellAbility ma) {
            this.source = source;
            this.ma = ma;
        }

        Option copy() {
            try {
                return (Option) clone();
            } catch (final CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }

        int inputSize() {
            return input == null ? 0 : input.getCMC();
        }
    }

    /** A card with mana abilities. Only one of its options can be used. */
    static final class Source {
        final Card host;
        final List<Option> options = new ArrayList<>(2);
        int index;
        /** The types the source makes without losing anything but life. */
        int freeMask;
        /** The keys of its options. */
        String key;

        Source(final Card host) {
            this.host = host;
        }
    }

    /** The model as text, for a failed payment and for {@link ManaPlanner#explain}. */
    @Override
    public String toString() {
        final StringBuilder b = new StringBuilder();
        for (final List<Source> list : Arrays.asList(simple, complex)) {
            for (final Source s : list) {
                b.append(' ').append(s.host).append(':');
                for (final Option o : s.options) {
                    b.append(" {");
                    for (final int unit : o.units) {
                        for (final byte type : ManaAtom.MANATYPES) {
                            b.append((unit & type) != 0 ? MagicColor.toShortString(type) : "");
                        }
                        b.append((unit & SNOW) != 0 ? "s " : " ");
                    }
                    b.append("costs ").append(o.input).append(", life ").append(o.life).append(", loss ").append(o.loss)
                            .append(o.uses == null ? "" : ", uses " + o.uses)
                            .append(o.price == null ? "" : ", price " + ManaPlanner.priceText(o.price)).append('}');
                }
            }
        }
        return b.toString();
    }

    private final Player ai;
    private final SpellAbility sa;
    private final boolean checkPlayable;
    private final boolean real;
    private final boolean effect;
    private final Collection<Card> unavailable;
    private final int reservedLife;
    /** The abilities that could not be activated earlier in this payment. */
    final Set<SpellAbility> excluded = new HashSet<>();
    private final boolean notSameCard;
    /** Collects why each card or ability was left out, or null when nobody asked. */
    private final StringBuilder notes;

    /** Sources whose every option adds one mana and costs none, and the others. */
    final List<Source> simple = new ArrayList<>();
    final List<Source> complex = new ArrayList<>();
    /** Two sources can't both be used, because the cost of one takes the other. */
    boolean clashes;
    private boolean replacements;
    private String replacementColor = "G";
    private int energy;
    /** The cards that the other costs of the mana abilities tap or give up. */
    private final Set<Card> fodder = new HashSet<>();
    private final List<Option> painful = new ArrayList<>();

    ManaSources(final Player ai, final SpellAbility sa, final boolean checkPlayable, final boolean real, final boolean effect,
            final Collection<Card> unavailable, final int reservedLife, final boolean notSameCard, final StringBuilder notes) {
        this.ai = ai;
        this.sa = sa;
        this.checkPlayable = checkPlayable;
        this.real = real;
        this.effect = effect;
        this.unavailable = unavailable;
        this.reservedLife = reservedLife;
        this.notSameCard = notSameCard;
        this.notes = notes;
    }

    private boolean leftOut(final Object what, final String why) {
        if (notes != null) {
            notes.append("\n  left out ").append(what instanceof SpellAbility ma ? ma.getHostCard() + " [" + ma + "]" : what)
                    .append(": ").append(why);
        }
        return false;
    }

    /**
     * Finds the sources and their options as the game is now.
     * @return the life the payment may spend
     */
    int scan(final ManaCostBeingPaid cost) {
        simple.clear();
        complex.clear();
        painful.clear();
        fodder.clear();
        clashes = false;
        final int need = cost.getConvertedManaCost();
        final List<ComputerUtilMana.TapDamageSource> pain = ai.canLoseLife()
                ? ComputerUtilMana.tapDamageSources(ai) : Collections.emptyList();
        final boolean tapTriggers = hasTapsForManaTriggers();
        replacements = hasProduceManaReplacements();
        if (replacements) {
            final ManaCostShard first = cost.getDistinctShards().iterator().next();
            for (final byte c : MagicColor.WUBRGC) {
                if (first.canBePaidWithManaOfColor(c)) {
                    replacementColor = MagicColor.toShortString(c);
                    break;
                }
            }
        }
        energy = ai.getCounters(CounterEnumType.ENERGY);
        final PhaseHandler ph = ai.getGame().getPhaseHandler();
        final boolean attackersDeclared = ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS, ai) && ai.getGame().getCombat() != null;
        Boolean lotus = null;

        for (final ZoneType zone : new ZoneType[] { ZoneType.Battlefield, ZoneType.Hand, ZoneType.Command }) {
            for (final Card card : ai.getCardsIn(zone)) {
                if (card.getManaAbilities().isEmpty() || card == sa.getHostCard()) {
                    continue;
                }
                final List<SpellAbility> abilities = ComputerUtilMana.getAIPlayableMana(card);
                if (abilities.isEmpty() || !admitsCard(card, zone, attackersDeclared)) {
                    continue;
                }
                final List<Source> sources = new ArrayList<>(1);
                sources.add(new Source(card));
                final Map<String, List<Fodder>> given = new HashMap<>(0);
                for (final SpellAbility ma : abilities) {
                    ma.setActivatingPlayer(ai);
                    if (!admitsAbility(ma)) {
                        continue;
                    }
                    if (ai.isAI() && "BlackLotus".equals(ma.getParam("AILogic"))) {
                        if (lotus == null) {
                            lotus = SpecialCardAi.BlackLotus.shouldSpend(ai, need);
                        }
                        if (!lotus) {
                            leftOut(ma, "the spell is not worth a Black Lotus");
                            continue;
                        }
                    }
                    addOptions(sources, given, ma, need, tapTriggers, ComputerUtilMana.tapDamage(ai, ma, pain));
                }
                for (final Source source : sources) {
                    if (!source.options.isEmpty()) {
                        addSource(source);
                    }
                }
            }
        }
        if (clashes) {
            // which of two sources that can't both be used is used is for the search to settle
            final Set<Card> involved = new HashSet<>();
            for (final List<Source> list : Arrays.asList(simple, complex)) {
                for (final Source s : list) {
                    for (final Option o : s.options) {
                        if (o.uses != null) {
                            involved.add(s.host);
                            involved.addAll(o.uses);
                        }
                    }
                }
            }
            for (final Source s : new ArrayList<>(simple)) {
                if (involved.contains(s.host)) {
                    simple.remove(s);
                    complex.add(s);
                }
            }
        }
        final int budget = lifeBudget();
        for (int i = 0; i < simple.size(); i++) {
            simple.get(i).index = i;
        }
        for (int i = 0; i < complex.size(); i++) {
            complex.get(i).index = simple.size() + i;
        }
        return budget;
    }

    /**
     * Drops the options whose life the player can't afford: life is only spent while at least one point stays, on the
     * cheapest sources first.
     * @return the life left to spend after the worst option of every source that is kept
     */
    private int lifeBudget() {
        if (!ai.canLoseLife() || ai.cantLoseForZeroOrLessLife()) {
            return Integer.MAX_VALUE;
        }
        int budget = ai.getLife() - reservedLife - 1;
        painful.sort(Comparator.comparingInt(o -> o.life));
        final Set<Source> charged = new HashSet<>();
        for (final Option o : painful) {
            if (charged.contains(o.source)) {
                continue;
            }
            final int worst = o.source.options.stream().mapToInt(x -> x.life).max().orElse(0);
            final int limit = worst <= budget ? worst : o.life <= budget ? o.life : 0;
            budget -= limit;
            if (limit > 0) {
                charged.add(o.source);
            }
            if (o.source.options.removeIf(x -> x.life > limit)) {
                leftOut(o.source.host, "options that cost more than " + limit + " life, which the player can't afford");
            }
        }
        simple.removeIf(s -> s.options.isEmpty());
        complex.removeIf(s -> s.options.isEmpty());
        return budget;
    }

    private void addSource(final Source source) {
        boolean one = true;
        for (final Option o : source.options) {
            if (o.units.length != 1 || o.input != null) {
                one = false;
            }
            if (o.life > 0) {
                painful.add(o);
            }
            if (o.loss == 0 && o.input == null) {
                for (final int unit : o.units) {
                    source.freeMask |= unit;
                }
            }
        }
        (one ? simple : complex).add(source);
    }

    private boolean admitsCard(final Card card, final ZoneType zone, final boolean attackersDeclared) {
        if (unavailable.contains(card)) {
            return leftOut(card, "another payment has spoken for it");
        }
        if (zone == ZoneType.Battlefield) {
            if (ai.isAI() && ComputerUtil.sacrificePunished(ai, card)) {
                return leftOut(card, "an opponent punishes sacrificing it");
            }
            if (attackersDeclared && card.isCreature() && !card.hasKeyword(Keyword.VIGILANCE)
                    && ai.getGame().getCombat().getAttackers().contains(card)) {
                return leftOut(card, "it is attacking");
            }
        } else if (zone == ZoneType.Command && ai.isAI() && ComboCatalog.isWinComboPiece(card)
                && !ComboCatalog.canUseCommandManaSourceFor(ai, card, sa)) {
            return leftOut(card, "it is kept for a winning combo");
        }
        if (notSameCard && card.getName().equals(sa.getHostCard().getName())) {
            return leftOut(card, "the spell is not paid for with a card of its own name");
        }
        return !ComputerUtilMana.isManaSourceReserved(ai, card) || leftOut(card, "the AI reserves it for a later spell or phase");
    }

    /** The rules that keep the AI from using a mana ability for this spell at all. */
    private boolean admitsAbility(final SpellAbility ma) {
        final Card host = ma.getHostCard();
        final Cost cost = ma.getPayCosts();
        final boolean taps = cost.hasTapCost();
        if (excluded.contains(ma)) {
            return leftOut(ma, "it could not be activated earlier in this payment");
        }
        if (checkPlayable && !ma.canPlay()) {
            return leftOut(ma, "it can't be activated now");
        }
        if (taps && AiCardMemory.isRememberedCard(ai, host, MemorySet.PAYS_TAP_COST)) {
            return leftOut(ma, "its card is already tapped for another cost");
        }
        if (!ComputerUtilCost.checkLifeCost(ai, cost, host, 1, ma)) {
            return leftOut(ma, "its life cost is too high");
        }
        final AbilitySub sub = ma.getSubAbility();
        if (sub != null && !SpellApiToAi.Converter.get(sub).chkDrawbackWithSubs(ai, sub).willingToPlay()) {
            return leftOut(ma, "the AI does not want its other effect");
        }
        if ((checkPlayable || real) && !CostPayment.canPayAdditionalCosts(cost, ma, false)) {
            return leftOut(ma, "its other costs can't be paid");
        }
        if (ComputerUtilCost.isSacrificeSelfCost(cost) && sa.isTargeting(host)) {
            return leftOut(ma, "the spell targets the card it would sacrifice");
        }
        if (!ai.isAI()) {
            return true;
        }
        if (cost.hasSpecificCostType(CostDiscard.class) && ComboPlan.holdsKillPiece(ai)) {
            return leftOut(ma, "the hand holds a combo piece it could discard");
        }
        // exiling another creature for mana (Food Chain) is for a loop, not for paying a spell
        for (final CostPart p : cost.getCostParts()) {
            if (p instanceof CostExile && !p.payCostFromSource() && String.valueOf(p.getType()).contains("Creature")) {
                return leftOut(ma, "it exiles another creature");
            }
        }
        if (!ManaSacrifice.worthIt(ai, ma, sa)) {
            return leftOut(ma, "the spell is not worth what it sacrifices");
        }
        final Card saHost = sa.getHostCard();
        boolean keptForSpell = false;
        if (sa.getApi() == ApiType.Animate) {
            keptForSpell = saHost.isAura() && "Enchanted".equals(sa.getParam("Defined")) && host == saHost.getEnchantingCard() && taps
                    || saHost.isLand() && host.isLand() && AnimateAi.isAnimatedThisTurn(ai, host);
        } else if (sa.getApi() == ApiType.Pump) {
            keptForSpell = (saHost.isInstant() || saHost.isSorcery()) && host.isCreature() && taps
                    && sa.getTargets().getTargetCards().contains(host);
        } else if (sa.getApi() == ApiType.Attach) {
            keptForSpell = sa.isEquip() && taps && host.equals(sa.getTargetCard()) && ai.getGame().getPhaseHandler().isPlayerTurn(ai)
                    && ai.getGame().getPhaseHandler().getPhase().isBefore(PhaseType.COMBAT_DECLARE_ATTACKERS)
                    && CombatUtil.canAttack(host)
                    || "AvoidPayingWithAttachTarget".equals(saHost.getSVar("AIPaymentPreference")) && host.equals(sa.getTargetCard())
                    && CardLists.count(ai.getCardsIn(ZoneType.Battlefield),
                            CardPredicates.nameEquals(host.getName()).and(CardPredicates.UNTAPPED)) > 1;
        }
        return !keptForSpell || leftOut(ma, "the spell wants its card untapped");
    }

    private boolean hasTapsForManaTriggers() {
        for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            for (final Trigger t : c.getTriggers()) {
                if (t.getMode() == TriggerType.TapsForMana && t.isStatic()) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasProduceManaReplacements() {
        for (final ZoneType zone : new ZoneType[] { ZoneType.Battlefield, ZoneType.Command }) {
            for (final Card c : ai.getGame().getCardsIn(zone)) {
                for (final ReplacementEffect re : c.getReplacementEffects()) {
                    if (re.getMode() == ReplacementType.ProduceMana) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** What one activation of a mana ability costs besides tapping its card. */
    private static final class Terms {
        ManaCost input;
        int life;
        int loss;
        int energy;
        /** How often the ability can be activated for one payment. */
        int repeats;
        /** Any number of counters can be removed for that much mana. */
        boolean xCounters;
        /** Each activation costs something, so further ones are worth planning. */
        boolean paid;
        /** The costs that the AI's cost decisions pay with other cards. */
        final List<CostPart> others = new ArrayList<>(0);
    }

    /** Reads the costs of the ability, or returns null if they can't be paid at all. */
    private Terms terms(final SpellAbility ma, final int tapDamage) {
        final Cost cost = ma.getPayCosts();
        final Card host = ma.getHostCard();
        final Terms t = new Terms();
        t.repeats = cost.hasTapCost() || cost.hasSpecificCostType(CostUntap.class) || limited(ma) ? 1 : MAX_REPEATS;
        t.life = ComputerUtilMana.getLifeCost(ma) + tapDamage;
        if (ComputerUtilMana.getLifeCost(ma) > 0) {
            // the life the ability may spend, with the limit its script sets for the AI
            final int uses = ComputerUtilMana.maxLifeManaUses(ai, ma, reservedLife);
            if (uses == 0) {
                leftOut(ma, "its life cost is over the limit for the AI");
                return null;
            }
            t.repeats = t.repeats == 1 ? 1 : uses;
            t.paid = true;
        }
        for (final CostPart p : cost.getCostParts()) {
            if (p instanceof CostTap || p instanceof CostPayLife) {
                continue;
            }
            t.paid = true;
            if (p instanceof CostPartMana) {
                t.input = ComputerUtilMana.getManaCostToActivate(ma);
            } else if (p instanceof CostPayEnergy) {
                t.energy = p.getAbilityAmount(ma);
            } else if ((p instanceof CostSacrifice || p instanceof CostExile) && p.payCostFromSource()) {
                t.loss += host.isLand() ? ManaPlanner.PERMANENT : ManaPlanner.ONE_SHOT;
                t.repeats = 1;
            } else if (p instanceof CostRemoveCounter remove && p.payCostFromSource()) {
                if (ComputerUtilMana.removableXCounters(ma) >= 0) {
                    t.xCounters = true;
                    t.repeats = 1;
                } else {
                    final int amount = p.getAbilityAmount(ma);
                    t.loss += ManaPlanner.COUNTER * amount;
                    t.repeats = Math.min(t.repeats, amount <= 0 || remove.counter == null ? 1 : host.getCounters(remove.counter) / amount);
                }
            } else {
                t.others.add(p);
            }
        }
        if (t.input != null && (sa.isManaAbility() || sa.getHostCard() == host)) {
            leftOut(ma, "a filter does not pay for a filter or for its own card");
            return null;
        }
        return t;
    }

    /** The options of one activation: each way to choose the mana that the ability and the triggers on it add. */
    private List<Option> production(final Source source, final SpellAbility ma, final Terms terms, final int need,
            final boolean tapTriggers) {
        final SpellAbility part = ComputerUtilMana.activeManaPart(ma);
        final AbilityManaPart mp = part.getManaPart();
        final Card host = ma.getHostCard();
        final int flags = (host.isSnow() ? SNOW : 0) | (mp.getManaRestrictions().contains("CantPayGenericCosts") ? NO_GENERIC : 0)
                | (mp.getManaRestrictions().isEmpty() && mp.getExtraManaRestriction().isEmpty() ? 0 : NO_INPUT);
        final int allowed = allowedTypes(host);
        final boolean rider = mp.cannotCounterPaidWith(sa);
        final boolean variable = ma.hasParam("Amount") && !StringUtils.isNumeric(ma.getParam("Amount"));
        final List<Option> made = new ArrayList<>(2);
        final int maxX = terms.xCounters ? Math.min(ComputerUtilMana.removableXCounters(ma), need) : 0;
        final Integer oldX = ma.getXManaCostPaid();
        for (int x = 0; x <= maxX && allowed != 0; x++) {
            if (terms.xCounters) {
                ma.setXManaCostPaid(x);
            }
            final int first = made.size();
            baseOptions(source, ma, part, mp, allowed, flags, made);
            for (final Option o : made.subList(first, made.size())) {
                o.counters = terms.xCounters ? x : -1;
                o.loss = terms.loss + (terms.xCounters ? ManaPlanner.COUNTER * x : 0);
                o.input = terms.input;
                o.life = terms.life;
                o.rider = rider;
                o.variable = variable;
            }
        }
        if (terms.xCounters) {
            ma.setXManaCostPaid(oldX);
        }
        made.removeIf(o -> o.units.length == 0);
        if (made.isEmpty()) {
            leftOut(ma, "it adds no mana that may be spent on this");
        }
        if (!tapTriggers || !ma.getPayCosts().hasTapCost()) {
            return made;
        }
        final List<Option> withTriggers = new ArrayList<>(made.size());
        for (final Option o : made) {
            addTriggerMana(o, allowed, flags, withTriggers);
        }
        return withTriggers;
    }

    /**
     * Adds the options of one mana ability to the first source, and those of each further activation of an ability
     * that can be activated again to a source of its own.
     */
    private void addOptions(final List<Source> sources, final Map<String, List<Fodder>> givenByCost, final SpellAbility ma,
            final int need, final boolean tapTriggers, final int tapDamage) {
        final AbilityManaPart mp = ComputerUtilMana.activeManaPart(ma).getManaPart();
        if (mp == null || !mp.meetsManaRestrictions(sa)) {
            leftOut(ma, "its mana can't be spent on this");
            return;
        }
        final Terms terms = terms(ma, tapDamage);
        if (terms == null) {
            return;
        }
        final List<Option> options = production(sources.get(0), ma, terms, need, tapTriggers);
        if (options.isEmpty()) {
            return;
        }
        final AiCostDecision decider = terms.others.isEmpty() || !(ai.getController() instanceof PlayerControllerAi) ? null
                : new AiCostDecision(ai, ma, effect, true);
        if (decider != null) {
            decider.exclude(reserved(true), reserved(false));
        }
        final boolean single = terms.input == null && options.stream().allMatch(o -> o.units.length == 1);
        final int repeats = terms.paid ? Math.min(terms.repeats, single ? Math.max(1, need) : MAX_REPEATS) : 1;
        // an ability that is used once can tap one of several other cards: each choice is an option of its own
        final boolean choices = repeats == 1 && decider != null && ma.getPayCosts().hasSpecificCostType(CostTapType.class);
        // abilities of one card with the same other costs share what each activation gives up
        final List<Fodder> shared = terms.others.isEmpty() ? null
                : givenByCost.computeIfAbsent(terms.others.toString(), k -> new ArrayList<>(1));
        for (int n = 0; n < (choices ? MAX_CHOICES : repeats) && terms.energy <= energy; n++) {
            Fodder given = null;
            if (shared != null) {
                if (n == shared.size()) {
                    given = fodder(ma, terms.others, decider, n);
                    if (given == null) {
                        break;
                    }
                    shared.add(given);
                }
                given = shared.get(n);
            }
            if (n == 0 || !choices) {
                energy -= terms.energy;
            }
            // the same activation of two abilities of a card is one source, of which one option is used
            final int slot = choices ? 0 : n;
            if (slot == sources.size()) {
                sources.add(new Source(ma.getHostCard()));
            }
            final Source target = sources.get(slot);
            for (final Option o : options) {
                final Option one = o.copy();
                one.source = target;
                if (given != null) {
                    one.loss += given.loss;
                    one.uses = given.uses;
                    one.fodder = given;
                }
                target.options.add(one);
            }
        }
        if (choices && shared != null) {
            // a choice is not taken yet, so another card's ability may offer the same card; the search uses it once
            for (final Fodder choice : shared) {
                fodder.removeAll(choice.tapped);
            }
        }
    }

    private static boolean limited(final SpellAbility ma) {
        return ma.getRestrictions() != null
                && (ma.getRestrictions().getLimitToCheck() != null || ma.getRestrictions().getGameLimitToCheck() != null);
    }

    /** What one activation taps and gives up for the costs that use other cards. */
    static final class Fodder {
        /** What the AI decided to pay each of those costs with; the payment pays them as decided here. */
        final Map<CostPart, PaymentDecision> decisions = new LinkedHashMap<>(2);
        final List<Card> tapped = new ArrayList<>(1);
        final List<Card> givenUp = new ArrayList<>(1);
        final List<Card> sacrificed = new ArrayList<>(1);
        /** Those of the cards that then can't make mana themselves, or null. */
        List<Card> uses;
        int loss;

        /** Whether the cards are still where the decisions found them. */
        boolean intact() {
            for (final Card c : tapped) {
                if (c.isTapped() || c.getGame().getCardState(c) != c) {
                    return false;
                }
            }
            for (final Card c : givenUp) {
                if (c.getGame().getCardState(c) != c) {
                    return false;
                }
            }
            return true;
        }
    }

    /** The cards that an earlier payment or this spell has spoken for, which no other cost may tap or sacrifice. */
    Set<Card> reserved(final boolean fromTapping) {
        final Set<Card> cards = new HashSet<>(unavailable);
        final Set<Card> remembered = AiCardMemory.getMemorySet(ai, fromTapping ? MemorySet.PAYS_TAP_COST : MemorySet.PAYS_SAC_COST);
        if (remembered != null) {
            cards.addAll(remembered);
        }
        // the spell's own card can be tapped for another card's mana, unless its own cost taps it
        if (!fromTapping || sa.getPayCosts() != null && sa.getPayCosts().hasTapCost()) {
            cards.add(sa.getHostCard());
        }
        return cards;
    }

    /**
     * Asks the AI's own cost decisions what it would pay the other costs of the ability with.
     * @return null if they can't be paid, or only with a card that is already spoken for
     */
    private Fodder fodder(final SpellAbility ma, final List<CostPart> others, final AiCostDecision decider, final int activation) {
        final Fodder result = new Fodder();
        if (decider == null) {
            // without an AI controller nothing can be decided ahead, so one activation is taken on trust
            return activation == 0 ? result : null;
        }
        for (final CostPart p : others) {
            final PaymentDecision d = p.accept(decider);
            if (d == null) {
                if (activation == 0) {
                    leftOut(ma, "the AI finds nothing to pay " + p + " with");
                }
                return null;
            }
            result.decisions.put(p, d);
            for (final Card c : d.cards) {
                if (p instanceof CostTapType) {
                    result.tapped.add(c);
                } else {
                    result.givenUp.add(c);
                    if (p instanceof CostSacrifice) {
                        result.sacrificed.add(c);
                    }
                    result.loss += p.isReusable() ? 0 : c.isLand() ? ManaPlanner.PERMANENT : c.isToken() ? ManaPlanner.ONE_SHOT : ManaPlanner.CARD;
                    // a card that is given up can still be tapped for mana first, but not used up for it
                    if (c.getManaAbilities().allMatch(m -> m.getPayCosts().hasTapCost())) {
                        continue;
                    }
                }
                if (result.uses == null) {
                    result.uses = new ArrayList<>();
                }
                result.uses.add(c);
                clashes = true;
            }
        }
        final List<Card> cards = new ArrayList<>(result.tapped);
        cards.addAll(result.givenUp);
        if (!Collections.disjoint(reserved(false), result.givenUp) || !Collections.disjoint(fodder, cards)
                || new HashSet<>(cards).size() < cards.size()) {
            if (activation == 0) {
                leftOut(ma, "another ability has spoken for what it would tap or give up");
            }
            return null;
        }
        fodder.addAll(cards);
        return result;
    }

    private int allowedTypes(final Card host) {
        if (!sa.hasParam("ManaRestriction")) {
            return sa.allowsPayingWithShard(host, (byte) ManaAtom.WHITE) ? TYPES : 0;
        }
        int mask = 0;
        for (final byte type : ManaAtom.MANATYPES) {
            if (sa.allowsPayingWithShard(host, type)) {
                mask |= type;
            }
        }
        return mask;
    }

    private void baseOptions(final Source source, final SpellAbility ma, final SpellAbility part, final AbilityManaPart mp,
            final int allowed, final int flags, final List<Option> out) {
        if (mp.isComboMana()) {
            int mask = 0;
            for (final String c : mp.getComboColors(part).split(" ")) {
                mask |= ManaAtom.fromName(c);
            }
            mask &= allowed;
            final int amount = part.amountOfManaGenerated(false);
            if (mask == 0 || amount <= 0) {
                return;
            }
            if (mp.getOrigProduced().contains("Different")) {
                // each mana of a different color: one option for each choice of colors
                for (int colors = 1; colors <= mask; colors++) {
                    if ((colors & ~mask) == 0 && Integer.bitCount(colors) == amount) {
                        final StringJoiner express = new StringJoiner(" ");
                        for (final byte type : ManaAtom.MANATYPES) {
                            if ((colors & type) != 0) {
                                express.add(MagicColor.toShortString(type));
                            }
                        }
                        addFixed(source, ma, mp, express.toString(), flags, allowed, out);
                    }
                }
                return;
            }
            if (replacements) {
                for (final byte type : ManaAtom.MANATYPES) {
                    if ((mask & type) != 0) {
                        addFixed(source, ma, mp, StringUtils.repeat(MagicColor.toShortString(type), " ", amount), flags, allowed, out);
                    }
                }
                return;
            }
            final Option o = new Option(source, ma);
            o.units = new int[amount];
            Arrays.fill(o.units, mask | flags);
            o.pick = true;
            out.add(o);
            return;
        }
        if (ma.getApi() == ApiType.ManaReflected || mp.isAnyMana() && !mp.choosesColorOnResolution(part)) {
            int mask = 0;
            if (ma.getApi() == ApiType.ManaReflected) {
                for (final String c : CardUtil.getReflectableManaColors(ma)) {
                    mask |= ManaAtom.fromName(c);
                }
            } else {
                mask = COLORS;
            }
            mask &= allowed;
            if (mask == 0) {
                return;
            }
            final int[] probe = produced(ma, mp, MagicColor.toShortString((byte) Integer.lowestOneBit(mask)), flags);
            if (probe.length == 1 && !replacements) {
                final Option o = new Option(source, ma);
                o.units = new int[] { mask | flags };
                o.pick = true;
                out.add(o);
                return;
            }
            for (final byte type : ManaAtom.MANATYPES) {
                if ((mask & type) != 0) {
                    addFixed(source, ma, mp, MagicColor.toShortString(type), flags, allowed, out);
                }
            }
            return;
        }
        if (mp.choosesColorOnResolution(part)) {
            for (final byte color : MagicColor.WUBRG) {
                if ((allowed & color) != 0) {
                    addFixed(source, ma, mp, MagicColor.toShortString(color), flags, allowed, out);
                }
            }
            return;
        }
        addFixed(source, ma, mp, null, flags, allowed, out);
    }

    private void addFixed(final Source source, final SpellAbility ma, final AbilityManaPart mp, final String express,
            final int flags, final int allowed, final List<Option> out) {
        final int[] units = produced(ma, mp, express, flags);
        boolean useful = false;
        for (int i = 0; i < units.length; i++) {
            if ((units[i] & allowed) == 0) {
                units[i] = 0;
            } else {
                useful = true;
            }
        }
        if (!useful) {
            return;
        }
        final Option o = new Option(source, ma);
        o.units = units;
        o.express = express;
        out.add(o);
    }

    /** The mana the engine says the ability adds with this color choice. */
    private int[] produced(final SpellAbility ma, final AbilityManaPart mp, final String express, final int flags) {
        if (express != null) {
            mp.setExpressChoice(express);
        }
        String mana = mp.isSpecialMana() ? mp.mana(ComputerUtilMana.activeManaPart(ma)) : GameActionUtil.generatedTotalMana(ma);
        if (express != null || mp.isSpecialMana()) {
            mp.clearExpressChoice();
        }
        if (replacements) {
            mana = ComputerUtilMana.replaceMana(ma, ai, mana, replacementColor);
        }
        return parse(mana, flags);
    }

    private static int[] parse(final String mana, final int flags) {
        if (mana.isEmpty()) {
            return new int[0];
        }
        int[] units = new int[4];
        int n = 0;
        for (final String token : mana.split(" ")) {
            int count = 1;
            int type;
            if (StringUtils.isNumeric(token)) {
                count = Integer.parseInt(token);
                type = ManaAtom.COLORLESS;
            } else if (token.equals("Any")) {
                type = COLORS;
            } else {
                type = ManaAtom.fromName(token);
                if (type == 0) {
                    continue;
                }
            }
            for (; count > 0; count--) {
                if (n == units.length) {
                    units = Arrays.copyOf(units, n * 2);
                }
                units[n++] = type | flags;
            }
        }
        return Arrays.copyOf(units, n);
    }

    /** Adds the mana of static triggers like Wild Growth, Fertile Ground and Mana Flare to the option. */
    private void addTriggerMana(final Option o, final int allowed, final int flags, final List<Option> out) {
        final StringBuilder made = new StringBuilder();
        int types = 0;
        for (final int unit : o.units) {
            types |= unit & TYPES;
            if (Integer.bitCount(unit & TYPES) == 1) {
                made.append(made.length() == 0 ? "" : " ").append(MagicColor.toShortString((byte) (unit & TYPES)));
            }
        }
        if (made.length() == 0) {
            made.append("Any");
        }
        final List<Trigger> triggers = ComputerUtilMana.getTapsForManaTriggers(o.ma, ai, made.toString());
        if (triggers.isEmpty()) {
            out.add(o);
            return;
        }
        final List<Integer> extra = new ArrayList<>(2);
        int anyColor = 0;
        int reflected = 0;
        for (final Trigger tr : triggers) {
            final SpellAbility trSA = tr.ensureAbility();
            if (trSA == null || !tr.isStatic()) {
                continue;
            }
            if (trSA.getApi() == ApiType.Mana) {
                final AbilityManaPart tmp = trSA.getManaPart();
                final int amount = AbilityUtils.calculateAmount(trSA.getHostCard(), trSA.getParamOrDefault("Amount", "1"), trSA);
                if (amount <= 0 || !tmp.meetsManaRestrictions(sa)) {
                    continue;
                }
                final int ok = allowedTypes(trSA.getHostCard());
                if (tmp.isAnyMana()) {
                    if ((ok & COLORS) == COLORS) {
                        anyColor += amount;
                    }
                    continue;
                }
                String produced = trSA.getParam("Produced");
                if (produced.equals("Chosen")) {
                    if (!trSA.getHostCard().hasChosenColor()) {
                        continue;
                    }
                    produced = MagicColor.toShortString(trSA.getHostCard().getChosenColor());
                }
                for (int i = 0; i < amount; i++) {
                    for (final int unit : parse(produced, 0)) {
                        extra.add((unit & ok) == 0 ? 0 : unit);
                    }
                }
            } else if (trSA.getApi() == ApiType.ManaReflected && "Produced".equals(trSA.getParam("ReflectProperty"))) {
                reflected++;
            }
        }
        if (extra.isEmpty() && anyColor == 0 && reflected == 0) {
            out.add(o);
            return;
        }
        // mana of "a type that land produced" follows the choice of the land's own mana
        final List<Option> bases = new ArrayList<>();
        if (reflected > 0 && o.pick && o.units.length == 1 && Integer.bitCount(o.units[0] & TYPES) > 1) {
            for (final byte type : ManaAtom.MANATYPES) {
                if ((o.units[0] & type) != 0) {
                    final Option fixed = o.copy();
                    fixed.units = new int[] { type | (o.units[0] & ~TYPES) };
                    fixed.pick = false;
                    fixed.express = MagicColor.toShortString(type);
                    bases.add(fixed);
                }
            }
        } else {
            bases.add(o);
        }
        for (final Option base : bases) {
            int baseTypes = 0;
            for (final int unit : base.units) {
                baseTypes |= unit & TYPES;
            }
            final List<Integer> units = new ArrayList<>(base.units.length + extra.size() + reflected + anyColor);
            for (final int unit : base.units) {
                units.add(unit);
            }
            base.own = base.units.length;
            units.addAll(extra);
            for (int i = 0; i < reflected; i++) {
                units.add(baseTypes & allowed);
            }
            if (anyColor == 1) {
                final Option one = base.copy();
                one.triggerUnit = units.size();
                units.add(COLORS);
                one.units = units.stream().mapToInt(Integer::intValue).toArray();
                out.add(one);
            } else if (anyColor > 1) {
                for (final byte color : MagicColor.WUBRG) {
                    final Option one = base.copy();
                    one.triggerColor = color;
                    final List<Integer> all = new ArrayList<>(units);
                    for (int i = 0; i < anyColor; i++) {
                        all.add((int) color);
                    }
                    one.units = all.stream().mapToInt(Integer::intValue).toArray();
                    out.add(one);
                }
            } else {
                final Option one = base.copy();
                one.units = units.stream().mapToInt(Integer::intValue).toArray();
                out.add(one);
            }
        }
    }
}

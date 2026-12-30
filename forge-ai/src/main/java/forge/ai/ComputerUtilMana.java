package forge.ai;

import com.google.common.collect.Lists;
import forge.ai.AiCardMemory.MemorySet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.ability.effects.ReplaceManaEffect;
import forge.game.card.*;
import forge.game.cost.*;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerPredicates;
import forge.game.replacement.ReplacementEffect;
import forge.game.replacement.ReplacementLayer;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityManaConvert;
import forge.game.staticability.StaticAbilityMode;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import forge.util.TextUtil;
import org.apache.commons.lang3.StringUtils;

import java.util.*;

public class ComputerUtilMana {
    private final static boolean DEBUG_MANA_PAYMENT = false;

    /**
     * A spell's own mana conversion (Prismatic: "spend mana as though it were mana of any color") belongs to a static
     * ability that only works while the spell is on the stack. The AI asks whether it can pay while the card is still in
     * its hand, so the conversion is applied from the card itself, or the AI never casts it without the right colors.
     */
    private static void applyOwnManaConvert(final ManaPool pool, final Player ai, final SpellAbility sa, final boolean effect) {
        final Card host = sa.getHostCard();
        if (effect || host == null || !sa.isSpell() || host.isInZone(ZoneType.Stack)) {
            return;
        }
        for (final StaticAbility stAb : host.getStaticAbilities()) {
            if (stAb.checkMode(StaticAbilityMode.ManaConvert) && "Stack".equals(stAb.getParam("EffectZone"))
                    && StaticAbilityManaConvert.checkManaConvert(stAb, ai, host, sa)) {
                AbilityUtils.applyManaColorConversion(pool, stAb.getParam("ManaConversion"));
            }
        }
    }

    public static boolean canPayManaCost(ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean effect) {
        //check copy of cost so it doesn't modify the exist cost being paid
        cost = new ManaCostBeingPaid(cost);
        return solve(ManaPlanner.Mode.CHECK, cost, sa, ai, true, effect, Collections.emptySet(), null,
                Collections.emptySet(), Collections.emptySet(), 0) != null;
    }
    public static boolean canPayManaCost(final SpellAbility sa, final Player ai, final int extraMana, final boolean effect) {
        return canPayManaCost(sa.getPayCosts(), sa, ai, extraMana, effect);
    }

    /**
     * Whether the AI may use life instead of a mana shard while paying a cost.
     * Keep the life-payment restrictions here so mana estimation and actual payment use the same rules.
     */
    public static boolean canPayLifeForManaShard(final Player ai, final SpellAbility sa, final int lifeAmount) {
        if (ai == null || sa == null || !ai.canPayLife(lifeAmount, false, sa)
                || (ai.getLife() <= lifeAmount && !ai.cantLoseForZeroOrLessLife())) {
            return false;
        }
        // an activated ability can be used again and again, so, like a PayLife cost (ComputerUtilCost.checkLifeCost),
        // its Phyrexian mana never takes the AI below the life it keeps; no card needs to opt in to this one
        if (ai.isAI() && sa.isActivatedAbility() && !ai.cantLoseForZeroOrLessLife()
                && ai.getLife() - lifeAmount < ComputerUtilCost.lifeToKeep(sa, 4)) {
            return false;
        }
        if (sa.hasParam("AIPhyrexianPayment")) {
            final String policy = sa.getParam("AIPhyrexianPayment");
            if ("Never".equals(policy)) {
                return false;
            }
            if (policy.startsWith("OnFatalDamage.")) {
                final int damage;
                try {
                    damage = Integer.parseInt(policy.substring(14));
                } catch (final NumberFormatException e) {
                    return false;
                }
                if (ai.getOpponents().stream().noneMatch(PlayerPredicates.lifeLessOrEqualTo(damage))) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean canPayManaCost(final Cost cost, final SpellAbility sa, final Player ai, final int extraMana, final boolean effect) {
        return payManaCost(cost, sa, ai, true, extraMana, true, effect);
    }

    public static boolean payManaCost(ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean effect) {
        return solve(ManaPlanner.Mode.PAY, cost, sa, ai, true, effect, Collections.emptySet(), null,
                Collections.emptySet(), Collections.emptySet(), 0) != null;
    }
    public static boolean payManaCost(final Cost cost, final Player ai, final SpellAbility sa, final boolean effect) {
        return payManaCost(cost, sa, ai, false, 0, true, effect);
    }
    private static boolean payManaCost(final Cost cost, final SpellAbility sa, final Player ai, final boolean test, final int extraMana, boolean checkPlayable, final boolean effect) {
        ManaCostBeingPaid manaCost = calculateManaCost(cost, sa, ai, test, extraMana, effect);
        return solve(test ? ManaPlanner.Mode.CHECK : ManaPlanner.Mode.PAY, manaCost, sa, ai, checkPlayable, effect,
                Collections.emptySet(), null, Collections.emptySet(), Collections.emptySet(), 0) != null;
    }

    /**
     * Return the number of colors used for payment for Converge
     */
    public static int getConvergeCount(final SpellAbility sa, final Player ai) {
        final ManaCostBeingPaid cost = calculateManaCost(sa.getPayCosts(), sa, ai, true, 0, false);
        preparePayment(cost, sa, ai, true, Collections.emptySet(), Collections.emptySet(), false);
        // TODO return -1 so API can bail out since it's unpayable
        return ManaPlanner.colorsSpent(cost, sa, ai);
    }

    // Does not check if mana sources can be used right now, just checks for potential chance.
    public static boolean hasEnoughManaSourcesToCast(final SpellAbility sa, final Player ai) {
        if (ai == null || sa == null)
            return false;
        sa.setActivatingPlayer(ai);
        return payManaCost(sa.getPayCosts(), sa, ai, true, 0, false, false);
    }

    public static CardCollection getManaSourcesToPayCost(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean effect) {
        final List<SpellAbility> payment = solve(ManaPlanner.Mode.PLAN, cost, sa, ai, true, effect, Collections.emptySet(), null,
                Collections.emptySet(), Collections.emptySet(), 0);
        if (payment == null) {
            return null;
        }
        return new CardCollection(payment.stream().map(s -> s.getHostCard()));
    }

    /**
     * For debugging a payment that looks wrong: which mana sources were left out and why, what the others cost, and
     * the plan. With cards to avoid, also the plan without them and where it is worse or better.
     */
    public static String explainPayment(final SpellAbility sa, final Player ai, final Collection<Card> avoid) {
        final ManaCostBeingPaid cost = calculateManaCost(sa.getPayCosts(), sa, ai, true, 0, false);
        preparePayment(cost, sa, ai, true, Collections.emptySet(), Collections.emptySet(), false);
        return ManaPlanner.explain(cost, sa, ai, avoid);
    }

    // payment plan for a forecast that leaves out sources and permanents already committed to earlier activations
    public static List<SpellAbility> getManaAbilitiesToPayCost(final ManaCostBeingPaid cost, final SpellAbility sa,
            final Player ai, final boolean effect, final Collection<Card> unavailableSources,
            final List<Mana> floatingManaSpent, final Collection<Card> reservedTappedCards,
            final Collection<Card> reservedSacrificedCards, final int reservedLife) {
        return solve(ManaPlanner.Mode.PLAN, new ManaCostBeingPaid(cost), sa, ai, true, effect, unavailableSources,
                floatingManaSpent, reservedTappedCards, reservedSacrificedCards, reservedLife);
    }

    private static List<SpellAbility> solve(final ManaPlanner.Mode mode, final ManaCostBeingPaid cost, final SpellAbility sa,
            final Player ai, final boolean checkPlayable, final boolean effect, final Collection<Card> unavailableSources,
            final List<Mana> floatingManaSpent, final Collection<Card> reservedTappedCards,
            final Collection<Card> reservedSacrificedCards, final int reservedLife) {
        final boolean test = mode != ManaPlanner.Mode.PAY;
        preparePayment(cost, sa, ai, test, reservedTappedCards, reservedSacrificedCards, effect);
        final List<SpellAbility> payment = ManaPlanner.run(mode, cost, sa, ai, checkPlayable, effect, unavailableSources,
                floatingManaSpent, reservedTappedCards, reservedSacrificedCards, reservedLife);
        if (payment == null && test) {
            // TODO should probably only record when canPlayAndPayFor
            final Set<ManaCostBeingPaid> unpaid = AiCardMemory.getMemorySet(ai, AiCardMemory.MemorySetMana.UNPAID_COSTS);
            if (unpaid != null) {
                unpaid.add(cost);
            }
        }
        return payment;
    }

    /** Resets the cost memory and applies the mana conversions that hold for this payment. */
    private static void preparePayment(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean test,
            final Collection<Card> reservedTappedCards, final Collection<Card> reservedSacrificedCards, final boolean effect) {
        // A filter's own cost is paid in the middle of another payment, which still needs what it has set aside.
        // The filter is among that; if it isn't, the ability is being activated on its own and starts afresh like any other.
        if (test || !sa.isManaAbility() || !AiCardMemory.isRememberedCard(ai, sa.getHostCard(), MemorySet.PAYS_TAP_COST)) {
            AiCardMemory.clearMemorySet(ai, MemorySet.PAYS_TAP_COST);
            AiCardMemory.clearMemorySet(ai, MemorySet.PAYS_SAC_COST);
        }
        // payments clear the shared cost memory, so put back what the forecast already committed
        for (final Card card : reservedTappedCards) {
            AiCardMemory.rememberCard(ai, card, MemorySet.PAYS_TAP_COST);
        }
        for (final Card card : reservedSacrificedCards) {
            AiCardMemory.rememberCard(ai, card, MemorySet.PAYS_SAC_COST);
        }
        adjustManaCostToAvoidNegEffects(cost, sa.getHostCard(), ai);
        final ManaPool manapool = ai.getManaPool();
        // Apply color/type conversion matrix if necessary (already done via autopay)
        if (ai.getControllingPlayer() == null) {
            manapool.restoreColorReplacements();
            CardPlayOption mayPlay = sa.getMayPlayOption();
            if (!effect) {
                if (sa.isSpell() && mayPlay != null) {
                    mayPlay.applyManaConvert(manapool);
                } else if (sa.isActivatedAbility() && sa.getGrantorStatic() != null && sa.getGrantorStatic().hasParam("ManaConversion")) {
                    AbilityUtils.applyManaColorConversion(manapool, sa.getGrantorStatic().getParam("ManaConversion"));
                }
            }
            if (sa.hasParam("ManaConversion")) {
                AbilityUtils.applyManaColorConversion(manapool, sa.getParam("ManaConversion"));
            }
            StaticAbilityManaConvert.manaConvert(manapool, ai, sa.getHostCard(), effect && !sa.isCastFromPlayEffect() ? null : sa);
            applyOwnManaConvert(manapool, ai, sa, effect);
        }
    }

    // like above, but the host also uses its own mana ability, e.g. a lone Mishra's Factory animating itself
    public static List<SpellAbility> getManaAbilitiesToPayWithHost(final ManaCostBeingPaid cost, final SpellAbility sa,
            final Player ai, final boolean effect, final Collection<Card> unavailableSources,
            final List<Mana> floatingManaSpent, final Collection<Card> reservedTappedCards,
            final Collection<Card> reservedSacrificedCards, final int reservedLife) {
        final Card host = sa.getHostCard();
        // the host can't be tapped both for the ability's own cost and for mana
        if (unavailableSources.contains(host) || sa.getPayCosts().hasTapCost()) {
            return null;
        }
        final Collection<Card> withoutHost = new CardCollection(unavailableSources);
        withoutHost.add(host);
        for (final SpellAbility manaAbility : getAIPlayableMana(host)) {
            manaAbility.setActivatingPlayer(ai);
            if (getManaToActivate(manaAbility) > 0 || !manaAbility.canPlay() || !manaAbility.checkRestrictions(ai)
                    || !activeManaPart(manaAbility).getManaPart().meetsManaRestrictions(sa)
                    || !canPayTestLifeCost(ai, manaAbility, reservedLife)
                    || !takesOnlyFromHost(manaAbility.getPayCosts())) {
                continue;
            }
            final ManaCostBeingPaid remaining = new ManaCostBeingPaid(cost);
            payMultipleMana(remaining, predictMana(manaAbility, sa, ai, ManaCostShard.GENERIC, ManaCostShard.GENERIC), ai);
            if (remaining.getConvertedManaCost() >= cost.getConvertedManaCost()) {
                continue; // it produces nothing this cost can use
            }
            final List<Mana> candidateFloatingMana = floatingManaSpent == null ? null : new ArrayList<>();
            final List<SpellAbility> payment = remaining.isPaid() ? new ArrayList<>()
                    : getManaAbilitiesToPayCost(remaining, sa, ai, effect, withoutHost, candidateFloatingMana,
                            reservedTappedCards, reservedSacrificedCards, reservedLife + getLifeCost(manaAbility));
            if (payment != null) {
                payment.add(manaAbility);
                if (floatingManaSpent != null && candidateFloatingMana != null) {
                    floatingManaSpent.addAll(candidateFloatingMana);
                }
                return payment;
            }
        }
        return null;
    }

    // the forecast can't reserve other permanents that the host's mana ability would sacrifice or tap
    private static boolean takesOnlyFromHost(final Cost cost) {
        return cost.getCostParts().stream()
                .allMatch(part -> part instanceof CostTap || part instanceof CostPayLife || part.payCostFromSource());
    }

    public static String predictMana(SpellAbility saPayment, Player ai, ManaCostShard toPay) {
        return predictMana(saPayment, null, ai, toPay, toPay);
    }

    private static String predictMana(SpellAbility saPayment, SpellAbility saPaidFor, Player ai, ManaCostShard toPay, ManaCostShard triggeredShard) {
        StringBuilder manaProduced = new StringBuilder(predictManaReplacement(saPayment, ai, toPay));
        String originalProduced = manaProduced.toString();

        if (originalProduced.isEmpty()) {
            return originalProduced;
        }

        // Run triggers like Nissa
        for (Trigger tr : getTapsForManaTriggers(saPayment, ai, originalProduced)) {
            SpellAbility trSA = tr.ensureAbility();
            // the mana of a trigger that uses the stack comes too late for this payment
            if (trSA == null || !tr.isStatic()) {
                continue;
            }
            if (ApiType.Mana.equals(trSA.getApi())) {
                int pAmount = AbilityUtils.calculateAmount(trSA.getHostCard(), trSA.getParamOrDefault("Amount", "1"), trSA);
                String produced = trSA.getParam("Produced");
                if (trSA.getManaPart().isAnyMana()) {
                    produced = MagicColor.toShortString(chooseColorForShard(triggeredShard, MagicColor.ALL_COLORS));
                } else if (produced.equals("Chosen")) {
                    produced = MagicColor.toShortString(trSA.getHostCard().getChosenColor());
                }
                // e.g. Imperiosaur can't be paid with the mana of an Aura
                if (saPaidFor == null || trSA.getManaPart().meetsManaRestrictions(saPaidFor)
                        && saPaidFor.allowsPayingWithShard(trSA.getHostCard(), MagicColor.fromName(produced.split(" ")[0]))) {
                    manaProduced.append(" ").append(StringUtils.repeat(produced, " ", pAmount));
                }
            } else if (ApiType.ManaReflected.equals(trSA.getApi())) {
                final String colorOrType = trSA.getParamOrDefault("ColorOrType", "Color");
                // currently Color or Type, Type is colors + colorless
                final String reflectProperty = trSA.getParam("ReflectProperty");

                if (reflectProperty.equals("Produced") && !originalProduced.isEmpty()) {
                    // check if a colorless shard can be paid from the trigger
                    if (toPay.equals(ManaCostShard.COLORLESS) && colorOrType.equals("Type") && originalProduced.contains("C")) {
                        manaProduced.append(" " + "C");
                    } else if (originalProduced.length() == 1) {
                        // if length is only one, and it either is equal C == Type
                        if (colorOrType.equals("Type") || !originalProduced.equals("C")) {
                            manaProduced.append(" ").append(originalProduced);
                        }
                    } else {
                        // should it look for other shards too?
                        boolean found = false;
                        for (String s : originalProduced.split(" ")) {
                            if (colorOrType.equals("Type") || !s.equals("C") && toPay.canBePaidWithManaOfColor(MagicColor.fromName(s))) {
                                found = true;
                                manaProduced.append(" ").append(s);
                                break;
                            }
                        }
                        // no good mana found? just add the first generated color
                        if (!found) {
                            for (String s : originalProduced.split(" ")) {
                                if (colorOrType.equals("Type") || !s.equals("C")) {
                                    manaProduced.append(" ").append(s);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        return manaProduced.toString();
    }

    // no color is chosen yet for combination mana, so "Combo W U" would count as three mana for ManaAmount
    private static String manaForReplacementCheck(String produced, SpellAbility ma) {
        return produced.startsWith("Combo ") ? StringUtils.repeat("C", " ", ma.amountOfManaGenerated(false)) : produced;
    }

    /**
     * The colour that the spells still to be paid for lack the most of, among the offered ones, or 0 when the pool covers
     * them all: an any-colour mana ability (Lion's Eye Diamond, a Lotus Petal) chose the most common colour of the hand,
     * which was the black of Dark Ritual and Infernal Tutor when the Burning Wish in the same hand needed a red, and
     * the white of nothing at all once the Diamond had discarded the hand. Pips of one colour only count (hybrid and
     * phyrexian shards are left out).
     */
    public static byte colorShortfall(final Player ai, final Iterable<Card> spells, final byte offered) {
        final int[] need = new int[MagicColor.WUBRG.length];
        for (final Card c : spells) {
            if (c.isLand() || c.getManaCost() == null) {
                continue;
            }
            for (final ManaCostShard shard : c.getManaCost()) {
                final int mask = shard.getColorMask();
                for (int i = 0; i < MagicColor.WUBRG.length; i++) {
                    if (mask == MagicColor.WUBRG[i]) {
                        need[i]++;
                    }
                }
            }
        }
        byte best = 0;
        int most = 0;
        for (int i = 0; i < MagicColor.WUBRG.length; i++) {
            final byte color = MagicColor.WUBRG[i];
            final int lacks = need[i] - ai.getManaPool().getAmountOfColor(color);
            if ((offered & color) != 0 && lacks > most) {
                most = lacks;
                best = color;
            }
        }
        return best;
    }

    // shared by predictMana and the AI's real choice, so a payment makes the color it was planned with
    public static byte chooseColorForShard(ManaCostShard shard, byte offered) {
        final int colors = offered & shard.getColorMask();
        return (byte) Integer.lowestOneBit(colors != 0 ? colors : offered);
    }

    static List<Trigger> getTapsForManaTriggers(SpellAbility saPayment, Player ai, String produced) {
        final Map<AbilityKey, Object> runParams = AbilityKey.mapFromCard(saPayment.getHostCard());
        runParams.put(AbilityKey.Activator, ai); // assuming AI would only ever gives itself mana
        runParams.put(AbilityKey.AbilityMana, saPayment);
        runParams.put(AbilityKey.Produced, produced);
        return ai.getGame().getTriggerHandler().getActiveTrigger(TriggerType.TapsForMana, runParams);
    }

    private static String predictManaReplacement(SpellAbility saPayment, Player ai, ManaCostShard toPay) {
        Card hostCard = saPayment.getHostCard();
        final String manaProduced = toPay.isSnow() && hostCard.isSnow() ? "S" : GameActionUtil.generatedTotalMana(saPayment);
        // an effect that lets its controller choose a color gets the first one that pays the shard
        byte rs = MagicColor.GREEN;
        for (byte c : MagicColor.WUBRGC) {
            if (toPay.canBePaidWithManaOfColor(c)) {
                rs = c;
                break;
            }
        }
        return replaceMana(saPayment, ai, manaProduced, MagicColor.toShortString(rs));
    }

    /** What the mana of the ability becomes under the effects that replace mana production. */
    static String replaceMana(final SpellAbility saPayment, final Player ai, String manaProduced, final String anyColor) {
        final Card hostCard = saPayment.getHostCard();
        final Game game = hostCard.getGame();
        final Map<AbilityKey, Object> repParams = AbilityKey.mapFromAffected(hostCard);
        repParams.put(AbilityKey.Mana, manaForReplacementCheck(manaProduced, saPayment));
        repParams.put(AbilityKey.Activator, ai);
        repParams.put(AbilityKey.AbilityMana, saPayment); // RootAbility

        // TODO Damping Sphere might replace later?

        // add flags to replacementEffects to filter better?
        List<ReplacementEffect> reList = game.getReplacementHandler().getReplacementList(ReplacementType.ProduceMana, repParams, ReplacementLayer.Other);

        List<SpellAbility> replaceMana = Lists.newArrayList();
        List<SpellAbility> replaceType = Lists.newArrayList();
        List<SpellAbility> replaceAmount = Lists.newArrayList(); // currently only multi

        // try to guess the color the mana gets replaced to
        for (ReplacementEffect re : reList) {
            SpellAbility o = re.getOverridingAbility();

            if (o == null || o.getApi() != ApiType.ReplaceMana) {
                continue;
            }

            // this one does replace the amount too
            if (o.hasParam("ReplaceMana")) {
                replaceMana.add(o);
            } else if (o.hasParam("ReplaceType") || o.hasParam("ReplaceColor")) {
                // this one replaces the color/type
                // check if this one can be replaced into wanted mana shard
                replaceType.add(o);
            } else if (o.hasParam("ReplaceAmount")) {
                replaceAmount.add(o);
            }
        }

        // it is better to apply these ones first
        for (SpellAbility saMana : replaceMana) {
            manaProduced = ReplaceManaEffect.replaceMana(saMana, manaProduced, anyColor);
        }

        // then apply this one
        for (SpellAbility saMana : replaceType) {
            // combination mana with no color chosen yet keeps its marker, and only its colors are rewritten
            final String prefix = manaProduced.startsWith("Combo ") ? "Combo " : "";
            manaProduced = prefix + ReplaceManaEffect.replaceMana(saMana, manaProduced.substring(prefix.length()), anyColor);
        }

        // then multiply if able
        if (!replaceAmount.isEmpty()) {
            int totalAmount = 1;
            for (SpellAbility saMana : replaceAmount) {
                totalAmount *= Integer.parseInt(saMana.getParam("ReplaceAmount"));
            }
            manaProduced = StringUtils.repeat(manaProduced, " ", totalAmount);
        }

        return manaProduced;
    }

    // "Add {C}. If ..., instead add any color" scripts switch the root off and put the alternative in a sub-ability
    static SpellAbility activeManaPart(final SpellAbility ma) {
        if (ma.getSubAbility() == null) {
            return ma;
        }
        for (SpellAbility part = ma; part != null; part = part.getSubAbility()) {
            if (part.getManaPart() != null && part.metConditions()) {
                return part;
            }
        }
        return ma;
    }

    private static String manaOf(final SpellAbility ma) {
        final SpellAbility part = activeManaPart(ma);
        return part.getManaPart().mana(part);
    }

    /**
     * Counters this mana ability can remove from its host as its X cost, or -1 if it has no such cost, also costs mana, or makes combination mana.
     */
    static int removableCounters(final SpellAbility ma) {
        return ma.getPayCosts().hasManaCost() || activeManaPart(ma).getManaPart().isComboMana() ? -1 : removableXCounters(ma);
    }

    /** Counters this mana ability can remove from its host as its X cost, or -1 if it has no such cost. */
    static int removableXCounters(final SpellAbility ma) {
        final CostRemoveCounter remove = ma.getPayCosts().getCostPartByType(CostRemoveCounter.class);
        if (remove == null || remove.counter == null || !"X".equals(remove.getAmount()) || !remove.payCostFromSource()
                || !"Count$xPaid".equals(ma.getSVar("X"))) {
            return -1;
        }
        final Card host = ma.getHostCard();
        final int counters = host.getCounters(remove.counter);
        // removing +1/+1 counters must leave the creature alive
        if (remove.counter.is(CounterEnumType.P1P1) && host.isCreature() && !host.hasKeyword(Keyword.UNDYING)) {
            return Math.max(0, Math.min(counters, host.getLethalDamage() - 1));
        }
        return counters;
    }

    // returns true if sourceCard is reserved as a mana source for payment
    // for the future spell to be cast in another phase. However, if the spell ability that is
    // being considered for casting is high priority, then mana source reservation will be ignored.
    static boolean isManaSourceReserved(Player ai, Card sourceCard) {
        if (!ai.isAI() || !(ai.getController() instanceof PlayerControllerAi)) {
            return false;
        }

        final AiController flatMcAi = ((PlayerControllerAi)ai.getController()).getAi();
        if (flatMcAi.flatMonteCarloActive()) {
            // Flat Monte Carlo compares plays with every source free, and the heuristics reserve sources for the "next
            // spell" while they judge each candidate: a play it picked then found itself one or two mana short of its
            // own cost (Regal Force with six of seven, Force of Will with four of five) and was not cast
            return false;
        }

        // reserved for spell synchronization
        if (AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_NEXT_SPELL)) {
            return true;
        }

        PhaseType curPhase = ai.getGame().getPhaseHandler().getPhase();
        AiController aic = flatMcAi;

        // For combat tricks, always obey mana reservation
        if (curPhase == PhaseType.COMBAT_DECLARE_BLOCKERS || curPhase == PhaseType.CLEANUP) {
            if (ai.getGame().getPhaseHandler().isPlayerTurn(ai)) {
                AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_DECLBLK);
            } else {
                AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_ENEMY_DECLBLK);
                AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.CHOSEN_FOG_EFFECT);
            }
        } else if (AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_DECLBLK) ||
                AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_ENEMY_DECLBLK)) {
            // This mana source is held elsewhere for a combat trick.
            return true;
        }

        int chanceToReserve = aic.getIntProperty(AiProps.RESERVE_MANA_FOR_MAIN2_CHANCE);
        // TODO use Math.min(100 - AiAbilityDecision.rating(), chanceToReserve)
        if (chanceToReserve == 0 || !MyRandom.percentTrue(chanceToReserve)) {
            // using a reserved source might make rest of reservation pointless, but that's tricky to conclude
            return false;
        }

        if (curPhase == PhaseType.MAIN2 || curPhase == PhaseType.CLEANUP) {
            AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_MAIN2);
        } else if (AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_MAIN2)) {
            // mana source is held elsewhere for a Main 2 spell
            return true;
        }

        return false;
    }

    private static void adjustManaCostToAvoidNegEffects(ManaCostBeingPaid cost, final Card card, Player ai) {
        // Make mana needed to avoid negative effect a mandatory cost for the AI
        for (String manaPart : card.getSVar("ManaNeededToAvoidNegativeEffect").split(",")) {
            // convert long color strings to short color strings
            if (manaPart.isEmpty()) {
                continue;
            }

            byte mask = ManaAtom.fromName(manaPart);

            // make mana mandatory for AI
            if (!cost.needsColor(mask, ai.getManaPool()) && cost.getGenericManaAmount() > 0) {
                ManaCostShard shard = ManaCostShard.valueOf(mask);
                cost.increaseShard(shard, 1);
                cost.decreaseGenericMana(1);
            }
        }
    }

    /**
     * <p>
     * payMultipleMana.
     * </p>
     * @param mana
     *            a {@link java.lang.String} object.
     * @return a boolean.
     */
    private static String payMultipleMana(ManaCostBeingPaid testCost, String mana, final Player p) {
        List<String> unused = new ArrayList<>(4);
        for (String manaPart : TextUtil.split(mana, ' ')) {
            if (StringUtils.isNumeric(manaPart)) {
                for (int i = Integer.parseInt(manaPart); i > 0; i--) {
                    boolean wasNeeded = testCost.ai_payMana("1", p.getManaPool());
                    if (!wasNeeded) {
                        unused.add(Integer.toString(i));
                        break;
                    }
                }
            } else {
                String color = MagicColor.toShortString(manaPart);
                boolean wasNeeded = testCost.ai_payMana(color, p.getManaPool());
                if (!wasNeeded) {
                    unused.add(color);
                }
            }
        }
        return unused.isEmpty() ? null : StringUtils.join(unused, ' ');
    }

    /**
     * Calculate the ManaCost for the given SpellAbility.
     * @param sa The SpellAbility to calculate for.
     * @param test test
     * @param extraMana extraMana
     * @return ManaCost
     */
    public static ManaCostBeingPaid calculateManaCost(final Cost cost, final SpellAbility sa, final Player payer, final boolean test, final int extraMana, final boolean effect) {
        Card host = sa.getHostCard();
        Zone castFromBackup = null;
        if (test && sa.isSpell() && !host.isInZone(ZoneType.Stack)) {
            castFromBackup = host.getCastFrom();
            host.setCastFrom(host.getLastKnownZone());
        }

        Cost payCosts;
        if (test) {
            payCosts = CostAdjustment.adjust(cost, sa, effect);
            // prevent asking Human when only predicting
            if (!payer.getController().isAI()) {
                sa.setMaxWaterbend(null);
            }
        } else {
            // when not testing CostPayment already handled raise
            payCosts = cost;
        }
        CostPartMana manapart = payCosts != null ? payCosts.getCostMana() : null;
        final ManaCost mana = payCosts != null ? ( manapart == null ? ManaCost.ZERO : manapart.getManaCostFor(sa) ) : ManaCost.NO_COST;

        ManaCostBeingPaid manaCost = new ManaCostBeingPaid(mana);

        // Tack xMana Payments into mana here if X is a set value
        if (manaCost.getXcounter() > 0 || extraMana > 0) {
            int manaToAdd = 0;
            int xCounter = manaCost.getXcounter();
            if (test && extraMana > 0) {
                final int multiplicator = Math.max(xCounter, 1);
                manaToAdd = extraMana * multiplicator;
            } else {
                manaToAdd = AbilityUtils.calculateAmount(host, sa.getParamOrDefault("XAlternative", "X"), sa) * xCounter;
            }

            if (manaToAdd < 1 && payCosts != null && payCosts.getCostMana().getXMin() > 0) {
                // AI cannot really handle X costs properly but this keeps AI from violating rules
                manaToAdd = 1;
            }

            String xColor = sa.getXColor();
            if (xColor == null) {
                xColor = "1";
            }
            if (host.hasKeyword("Spend only colored mana on X. No more than one mana of each color may be spent this way.")) {
                xColor = "WUBRGX";
            }
            if (xCounter > 0) {
                manaCost.setXManaCostPaid(manaToAdd / xCounter, xColor);
            } else {
                manaCost.increaseShard(ManaCostShard.parseNonGeneric(xColor), manaToAdd);
            }

            if (!test) {
                sa.setXManaCostPaid(manaToAdd / xCounter);
            }
        }

        CostAdjustment.adjust(manaCost, sa, payer, null, test, effect);

        if ("NumTimes".equals(sa.getParam("Announce"))) { // e.g. the Adversary cycle
            ManaCost mkCost = sa.getPayCosts().getTotalMana();
            ManaCost mCost = ManaCost.ZERO;
            for (int i = 0; i < 10; i++) {
                mCost = ManaCost.combine(mCost, mkCost);
                ManaCostBeingPaid mcbp = new ManaCostBeingPaid(mCost);
                if (!canPayManaCost(mcbp, sa, sa.getActivatingPlayer(), true)) {
                    host.setSVar("NumTimes", "Number$" + i);
                    break;
                }
            }
        }

        if (test && sa.isSpell() && !host.isInZone(ZoneType.Stack)) {
            host.setCastFrom(castFromBackup);
        }

        return manaCost;
    }

    // This method can be used to estimate the total amount of mana available to the player,
    // including the mana available in that player's mana pool
    public static int getAvailableManaEstimate(final Player p) {
        return getAvailableManaEstimate(p, true);
    }
    public static int getAvailableManaEstimate(final Player p, final boolean checkPlayable) {
        int availableMana = 0;

        final CardCollectionView manaZones = CardCollection.combine(p.getCardsIn(ZoneType.Battlefield), p.getCardsIn(ZoneType.Command));
        final List<Card> srcs = CardLists.filter(manaZones, c -> !c.getManaAbilities().isEmpty());

        int maxProduced = 0;
        int producedWithCost = 0;
        int lifeSpent = 0;
        boolean hasSourcesWithNoManaCost = false;

        for (Card src : srcs) {
            maxProduced = 0;
            int lifeSpentByBest = 0;

            for (SpellAbility ma : src.getManaAbilities()) {
                ma.setActivatingPlayer(p);
                // mana that needs a sacrifice only counts when something that costs next to nothing can be given up
                if (!checkPlayable || ma.canPlay()) {
                    if (ManaSacrifice.isSacrificeMana(ma) && !ManaSacrifice.hasExpendableFodder(p, ma)) {
                        continue;
                    }
                    int costsToActivate = getManaToActivate(ma);
                    int producedTotal = -costsToActivate;
                    final int counters = removableCounters(ma);
                    final Integer xPaid = ma.getXManaCostPaid();
                    if (counters >= 0) {
                        ma.setXManaCostPaid(counters);
                    }
                    // a sub-ability can make the mana instead, when the first part's condition isn't met
                    for (SpellAbility part = ma; part != null; part = part.getSubAbility()) {
                        producedTotal += part.amountOfManaGenerated(true);
                    }
                    if (counters >= 0) {
                        ma.setXManaCostPaid(xPaid);
                    }
                    int lifeSpentByAbility = 0;
                    final int lifeCost = getLifeCost(ma);
                    if (lifeCost > 0) {
                        final int uses = maxLifeManaUses(p, ma, lifeSpent);
                        if (uses == 0) {
                            continue;
                        }
                        producedTotal *= uses;
                        lifeSpentByAbility = lifeCost * uses;
                    }

                    if (costsToActivate > 0) {
                        producedWithCost += producedTotal;
                    } else if (!hasSourcesWithNoManaCost) {
                        hasSourcesWithNoManaCost = true;
                    }

                    if (producedTotal > maxProduced || producedTotal == maxProduced && lifeSpentByAbility < lifeSpentByBest) {
                        maxProduced = producedTotal;
                        lifeSpentByBest = lifeSpentByAbility;
                    }
                }
            }

            availableMana += maxProduced;
            lifeSpent += lifeSpentByBest;
        }

        availableMana += p.getManaPool().totalMana();

        if (producedWithCost > 0 && !hasSourcesWithNoManaCost) {
            availableMana -= producedWithCost; // probably can't activate them, no other mana available
        }

        return availableMana;
    }

    /**
     * Renewable mana sources expected to remain available on the AI's next turn. Only battlefield permanents with
     * reusable mana abilities count: Command-zone effects such as Channel are temporary, cards in hand are not yet
     * sources, and one-shot sacrifice sources cannot be assumed to survive until the next turn.
     */
    public static CardCollection getManaSourcesForNextTurn(final Player ai) {
        final CardCollection sources = new CardCollection();
        if (ai == null) {
            return sources;
        }
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            for (final SpellAbility ability : getAIPlayableMana(c)) {
                final Cost cost = ability.getPayCosts();
                if (cost != null && cost.isReusuableResource()) {
                    sources.add(c);
                    break;
                }
            }
        }
        return sources;
    }

    /** A permanent of the table that damages whoever taps a land for mana (Manabarbs): its trigger and the effect of it. */
    static final class TapDamageSource {
        final Card host;
        final Trigger trigger;
        final SpellAbility effect;

        TapDamageSource(final Card host, final Trigger trigger, final SpellAbility effect) {
            this.host = host;
            this.trigger = trigger;
            this.effect = effect;
        }
    }

    /**
     * The permanents of the table that damage the one who taps a land, found in one pass over the battlefield. Empty (and
     * no allocation beyond that) in the games without a Manabarbs, which are nearly all of them.
     */
    /**
     * The effect of this trigger of the host when it damages the one who taps a land for mana (to the player of {@code ai}),
     * or null. The one criterion for "a permanent that hurts the tapper": the damage sources and the removal exemption share it.
     */
    public static SpellAbility tapDamageEffect(final Card host, final Trigger t, final Player ai) {
        if (t.getMode() != TriggerType.TapsForMana) {
            return null;
        }
        final SpellAbility effect = t.ensureAbility();
        if (effect == null || effect.getApi() != ApiType.DealDamage) {
            return null;
        }
        final String defined = effect.getParamOrDefault("Defined", "");
        return defined.equals("TriggeredActivator") || defined.equals("You") && host.getController().equals(ai) ? effect : null;
    }

    /** The permanent damages the one who taps a land for mana: it has a trigger that {@link #tapDamageEffect} accepts. */
    public static boolean damagesWhoeverTaps(final Card host, final Player ai) {
        for (final Trigger t : host.getTriggers()) {
            if (tapDamageEffect(host, t, ai) != null) {
                return true;
            }
        }
        return false;
    }

    static List<TapDamageSource> tapDamageSources(final Player ai) {
        List<TapDamageSource> found = null;
        for (final Card host : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            for (final Trigger t : host.getTriggers()) {
                final SpellAbility effect = tapDamageEffect(host, t, ai);
                if (effect != null) {
                    if (found == null) {
                        found = new ArrayList<>(2);
                    }
                    found.add(new TapDamageSource(host, t, effect));
                }
            }
        }
        return found == null ? Collections.<TapDamageSource>emptyList() : found;
    }

    private static int tapDamage(final Player ai, final Card source, final List<TapDamageSource> sources) {
        if (sources.isEmpty() || source == null || !source.isLand()) {
            return 0;
        }
        int total = 0;
        for (final TapDamageSource d : sources) {
            if (d.host == source) {
                continue; // the own triggers of a land (pain lands) are weighed by the sorting
            }
            final String valid = d.trigger.getParam("ValidCard");
            if (valid != null && !source.isValid(valid, d.host.getController(), d.host, null)) {
                continue;
            }
            int dmg = AbilityUtils.calculateAmount(d.host, d.effect.getParamOrDefault("NumDmg", "1"), d.effect);
            dmg = replaceTapDamage(ai, dmg, d.host);
            total += Math.max(0, dmg);
        }
        return total;
    }

    /**
     * The life that this one mana ability costs: what the permanents of the table do to whoever taps its land, plus the
     * damage of the ability itself (Ancient Tomb, the coloured ability of a pain land, City of Brass). Karplusan Forest's
     * colourless ability costs only the former, its coloured ones both.
     */
    static int tapDamage(final Player ai, final SpellAbility ma, final List<TapDamageSource> sources) {
        return tapDamage(ai, ma.getHostCard(), sources) + ownTapDamage(ai, ma);
    }

    /** The damage to the controller that the mana ability itself deals: its own sub-abilities and the Taps triggers of its host. */
    private static int ownTapDamage(final Player ai, final SpellAbility ma) {
        final Card host = ma.getHostCard();
        if (host == null) {
            return 0;
        }
        int total = 0;
        for (SpellAbility sub = ma.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
            if (sub.getApi() == ApiType.DealDamage && sub.getParamOrDefault("Defined", "").equals("You")) {
                total += Math.max(0, replaceTapDamage(ai,
                        AbilityUtils.calculateAmount(host, sub.getParamOrDefault("NumDmg", "1"), sub), host));
            }
        }
        for (final Trigger t : host.getTriggers()) {
            if (t.getMode() != TriggerType.Taps && t.getMode() != TriggerType.TapsForMana) {
                continue;
            }
            final SpellAbility effect = t.ensureAbility();
            if (effect != null && effect.getApi() == ApiType.DealDamage && effect.getParamOrDefault("Defined", "").equals("You")) {
                total += Math.max(0, replaceTapDamage(ai,
                        AbilityUtils.calculateAmount(host, effect.getParamOrDefault("NumDmg", "1"), effect), host));
            }
        }
        return total;
    }

    /**
     * Applies the damage replacements that can affect a tap trigger. Player.staticReplaceDamage covers the older global
     * replacements, while Ojer Axonil is a card-specific DamageDone replacement and is not included there yet.
     * Check both possible orders with the existing replacements and keep the larger result: underestimating this cost
     * can make the AI spend life it needs to survive.
     */
    private static int replaceTapDamage(final Player ai, final int damage, final Card source) {
        int replaced = ai.staticReplaceDamage(damage, source, false);
        if (damage <= 0 || !source.isRed()) {
            return replaced;
        }
        for (final Card ojer : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            if (!"Ojer Axonil, Deepest Might".equals(ojer.getName())
                    || !ojer.getController().equals(source.getController())
                    || !ai.getOpponents().contains(ojer.getController())) {
                continue;
            }
            final int power = ojer.getNetPower();
            if (damage < power) {
                // Ojer first, then the other replacements (e.g. Furnace of Rath).
                final int ojerFirst = ai.staticReplaceDamage(power, source, false);
                // Or the other replacements first, then Ojer. Use the conservative order for the life estimate.
                replaced = Math.max(replaced, Math.max(power, ojerFirst));
            }
        }
        return replaced;
    }

    /**
     * The damage the AI takes when it taps this land for mana because of the permanents of the table, whoever controls
     * them: Manabarbs ("whenever a player taps a land for mana, 1 damage to that player"), Burning Earth for the nonbasic
     * lands, Scald for the Islands, and the like. A damage doubler is counted through the replacement.
     */
    public static int tapDamage(final Player ai, final Card source) {
        return ai == null ? 0 : tapDamage(ai, source, tapDamageSources(ai));
    }

    /**
     * The life that paying for this play costs through Manabarbs and its kin. The payment is the one the AI would make:
     * the sources that the payment logic picks for the cost (colours, the mana that a source makes more than one of, the
     * mana pool, the costs that are not mana), each tap of a land that hurts counted once. Zero with nothing on the table
     * that hurts, without a payment being worked out.
     */
    public static int estimateTapDamage(final Player ai, final SpellAbility sa) {
        return tapDamage(ai, estimateTapPayment(ai, sa));
    }

    /**
     * The mana abilities that the payment logic would tap for this play: empty when nothing on the table hurts the one who
     * taps a land (no payment is worked out then) or when it is not payable (the other checks say so).
     */
    public static List<SpellAbility> estimateTapPayment(final Player ai, final SpellAbility sa) {
        if (ai == null || sa == null || sa.getPayCosts() == null || sa.getPayCosts().getTotalMana() == null) {
            return Collections.emptyList();
        }
        if (tapDamageSources(ai).isEmpty()) {
            return Collections.emptyList();
        }
        final ManaCostBeingPaid cost = calculateManaCost(sa.getPayCosts(), sa, ai, true, 0, false);
        final List<SpellAbility> payment = solve(ManaPlanner.Mode.PLAN, cost, sa, ai, true, false, Collections.emptySet(), null,
                Collections.emptySet(), Collections.emptySet(), 0);
        return payment == null ? Collections.<SpellAbility>emptyList() : payment;
    }

    /** The life that tapping the hosts of these mana abilities costs, each tap of a land that hurts counted once. */
    public static int tapDamage(final Player ai, final List<SpellAbility> payment) {
        if (payment.isEmpty()) {
            return 0;
        }
        final List<TapDamageSource> sources = tapDamageSources(ai);
        int damage = 0;
        for (final SpellAbility tap : payment) {
            damage += tapDamage(ai, tap, sources);
        }
        return damage;
    }

    public static CardCollection getAvailableManaSources(final Player ai, final boolean checkPlayable) {
        final CardCollectionView list = CardCollection.combine(ai.getCardsIn(ZoneType.Battlefield), ai.getCardsIn(ZoneType.Hand),
                ai.getCardsIn(ZoneType.Command));
        final List<Card> manaSources = CardLists.filter(list, c -> {
            if (ai.isAI() && ComputerUtil.sacrificePunished(ai, c) && c.isInZone(ZoneType.Battlefield)) {
                return false; // a Treasure that gives the AI poison counters when it is sacrificed (Bloodroot Apothecary)
            }
            for (final SpellAbility am : getAIPlayableMana(c)) {
                am.setActivatingPlayer(ai);
                if (!checkPlayable || (am.canPlay() && am.checkRestrictions(ai))) {
                    return true;
                }
            }
            return false;
        });

        final CardCollection sortedManaSources = new CardCollection();
        if (manaSources.isEmpty()) {
            return sortedManaSources;
        }

        final CardCollection otherManaSources = new CardCollection();
        final CardCollection useLastManaSources = new CardCollection();
        final CardCollection colorlessManaSources = new CardCollection();
        final CardCollection oneManaSources = new CardCollection();
        final CardCollection twoManaSources = new CardCollection();
        final CardCollection threeManaSources = new CardCollection();
        final CardCollection fourManaSources = new CardCollection();
        final CardCollection fiveManaSources = new CardCollection();
        final CardCollection anyColorManaSources = new CardCollection();

        // Sort mana sources
        // 1. Use lands that can only produce colorless mana without
        // drawback/cost first
        // 2. Search for mana sources that have a certain number of abilities
        // 3. Use lands that produce any color many
        // 4. all other sources (creature, costs, drawback, etc.)

        final boolean canDieToTapDamage = ai.canLoseLife() && !ai.cantLoseForZeroOrLessLife();
        final List<TapDamageSource> tapDamageSources = tapDamageSources(ai);
        final CardCollection painfulManaSources = new CardCollection();
        for (Card card : manaSources) {
            // exclude creature sources that will tap as a part of an attack declaration
            if (card.isCreature() && !card.hasKeyword(Keyword.VIGILANCE)
                    && ai.getGame().getPhaseHandler().is(PhaseType.COMBAT_DECLARE_ATTACKERS, ai) && ai.getGame().getCombat().getAttackers().contains(card)) {
                continue;
            }
            // exclude cards that will deal lethal damage when tapped
            if (canDieToTapDamage) {
                boolean dealsLethalOnTap = false;
                for (Trigger t : card.getTriggers()) {
                    if (t.getMode() == TriggerType.Taps || t.getMode() == TriggerType.TapsForMana) {
                        SpellAbility trigSa = t.getOverridingAbility();
                        if (trigSa.getApi() == ApiType.DealDamage && trigSa.getParamOrDefault("Defined", "").equals("You")) {
                            int numDamage = AbilityUtils.calculateAmount(card, trigSa.getParam("NumDmg"), null);
                            numDamage = ai.staticReplaceDamage(numDamage, card, false);
                            if (ai.getLife() <= numDamage) {
                                dealsLethalOnTap = true;
                                break;
                            }
                        }
                    }
                }
                if (dealsLethalOnTap) {
                    continue;
                }
            }

            // Manabarbs and its kin: a land that hurts is used last (and only as far as the life goes, below)
            if (canDieToTapDamage && !tapDamageSources.isEmpty() && tapDamage(ai, card, tapDamageSources) > 0) {
                painfulManaSources.add(card);
                continue;
            }

            if (card.isCreature() || card.isEnchanted()) {
                otherManaSources.add(card);
                continue; // don't use creatures before other permanents
            }

            int usableManaAbilities = 0;
            boolean needsLimitedResources = false;
            boolean unpreferredCost = false;
            boolean producesAnyColor = false;
            final List<SpellAbility> manaAbilities = getAIPlayableMana(card);

            for (final SpellAbility m : manaAbilities) {
                if (activeManaPart(m).getManaPart().isAnyMana()) {
                    producesAnyColor = true;
                }

                final Cost cost = m.getPayCosts();

                if (cost != null) {
                    // if the AI can't pay the additional costs skip the mana ability
                    m.setActivatingPlayer(ai);
                    if (!CostPayment.canPayAdditionalCosts(m.getPayCosts(), m, false)) {
                        continue;
                    }

                    if (!cost.isReusuableResource()) {
                        for (CostPart part : cost.getCostParts()) {
                            if (part instanceof CostSacrifice && !part.payCostFromSource()) {
                                unpreferredCost = true;
                            }
                        }
                        needsLimitedResources = !unpreferredCost;
                    }
                }

                AbilitySub sub = m.getSubAbility();
                // We really shouldn't be hardcoding names here. ChkDrawback should just return true for them
                if (sub != null && !card.getName().equals("Pristine Talisman") && !card.getName().equals("Zhur-Taa Druid")) {
                    if (!SpellApiToAi.Converter.get(sub).chkDrawbackWithSubs(ai, sub).willingToPlay()) {
                        continue;
                    }
                    needsLimitedResources = true; // TODO: check for good drawbacks (gainLife)
                }
                usableManaAbilities++;
            }

            if (unpreferredCost) {
                useLastManaSources.add(card);
            } else if (needsLimitedResources) {
                otherManaSources.add(card);
            } else if (producesAnyColor) {
                anyColorManaSources.add(card);
            } else if (usableManaAbilities == 1) {
                if (manaOf(manaAbilities.get(0)).equals("C")) {
                    colorlessManaSources.add(card);
                } else {
                    oneManaSources.add(card);
                }
            } else if (usableManaAbilities == 2) {
                twoManaSources.add(card);
            } else if (usableManaAbilities == 3) {
                threeManaSources.add(card);
            } else if (usableManaAbilities == 4) {
                fourManaSources.add(card);
            } else {
                fiveManaSources.add(card);
            }
        }
        sortedManaSources.addAll(sortedManaSources.size(), colorlessManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), oneManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), twoManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), threeManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), fourManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), fiveManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), anyColorManaSources);
        //use better creatures later
        ComputerUtilCard.sortByEvaluateCreature(otherManaSources);
        Collections.reverse(otherManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), otherManaSources);
        // This should be things like sacrifice other stuff.
        ComputerUtilCard.sortByEvaluateCreature(useLastManaSources);
        Collections.reverse(useLastManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), useLastManaSources);
        if (!painfulManaSources.isEmpty()) {
            // the cheapest lands first, so the life that they may cost (never the last point) buys the most mana
            final Map<Card, Integer> cost = new HashMap<>();
            for (final Card c : painfulManaSources) {
                cost.put(c, tapDamage(ai, c, tapDamageSources));
            }
            final List<Card> cheapestFirst = new ArrayList<>(painfulManaSources);
            cheapestFirst.sort(Comparator.comparingInt(cost::get));
            int tapBudget = ai.getLife() - 1;
            for (final Card c : cheapestFirst) {
                final int dmg = cost.get(c);
                if (dmg <= tapBudget) {
                    tapBudget -= dmg;
                    sortedManaSources.add(c);
                }
            }
        }

        if (DEBUG_MANA_PAYMENT) {
            System.out.println("DEBUG_MANA_PAYMENT: sortedManaSources = " + sortedManaSources);
        }
        return sortedManaSources;
    }

    /**
     * <p>
     * determineLeftoverMana.
     * </p>
     *
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @param player
     *            a {@link forge.game.player.Player} object.
     * @return a int.
     * @since 1.0.15
     */
    public static int determineLeftoverMana(final SpellAbility sa, final Player player, final boolean effect) {
        int max = 99;
        if (sa.hasParam("XMax")) {
            max = Math.min(max, AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("XMax"), sa));
        }
        if (sa.hasParam("AIXMax")) {
            // when maximum depends on X calculate once before to avoid running more expensive checks for higher limit
            sa.setXManaCostPaid(max);
            max = Math.min(max, AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("AIXMax"), sa));
        }
        for (int i = 1; i <= max; i++) {
            if (!canPayManaCost(sa.getRootAbility(), player, i, effect)) {
                return i - 1;
            }
        }
        return max;
    }

    /**
     * <p>
     * determineLeftoverMana.
     * </p>
     *
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @param player
     *            a {@link forge.game.player.Player} object.
     * @param shardColor
     *            a mana shard to specifically test for.
     * @return a int.
     * @since 1.5.59
     */
    public static int determineLeftoverMana(final SpellAbility sa, final Player player, final String shardColor, final boolean effect) {
        ManaCost origCost = sa.getRootAbility().getPayCosts().getTotalMana();

        String shardSurplus = shardColor;
        for (int i = 1; i < 100; i++) {
            ManaCost extra = new ManaCost(shardSurplus);
            if (!canPayManaCost(new ManaCostBeingPaid(ManaCost.combine(origCost, extra)), sa, player, effect)) {
                return i - 1;
            }
            shardSurplus += " " + shardColor;
        }
        return 99;
    }

    // life paid to activate an ability, e.g. a mana ability like Channel
    static int getLifeCost(final SpellAbility sa) {
        if (sa == null || sa.getPayCosts() == null) {
            return 0;
        }
        int amount = 0;
        for (final CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof CostPayLife payLife) {
                amount += payLife.getAbilityAmount(sa);
            }
        }
        return amount;
    }

    /** Whether a mana ability with a life cost can be activated repeatedly without tapping or consuming another resource. */
    private static boolean isRepeatableLifeManaAbility(final SpellAbility sa) {
        if (sa == null || sa.getPayCosts() == null || sa.getPayCosts().hasTapCost()) {
            return false;
        }
        boolean paysLife = false;
        for (final CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof CostPayLife) {
                paysLife = true;
            } else if (!part.isReusable()) {
                return false;
            }
        }
        return paysLife;
    }

    /** Number of life-paid activations that can be counted without spending the player's last life. */
    static int maxLifeManaUses(final Player player, final SpellAbility sa, final int lifeAlreadySpent) {
        final int lifeCost = getLifeCost(sa);
        if (lifeCost <= 0) {
            return 1;
        }
        int minimumLife = player.isAI() && sa.hasParam("AILifeThreshold") ? Integer.parseInt(sa.getParam("AILifeThreshold")) : 1;
        if (player.cantLoseForZeroOrLessLife()) {
            minimumLife = 0;
        }
        final int spendable = player.getLife() - lifeAlreadySpent - minimumLife;
        if (spendable < lifeCost) {
            return 0;
        }
        final int once = spendable / lifeCost;
        return isRepeatableLifeManaAbility(sa) ? once : 1;
    }

    /**
     * Test payments do not actually change life totals, so account for life committed to earlier activations here.
     * Otherwise a repeatable source such as Channel either gets used only once or appears to have unlimited life.
     */
    static boolean canPayTestLifeCost(final Player player, final SpellAbility sa, final int lifeAlreadySpent) {
        final int lifeCost = getLifeCost(sa);
        if (lifeCost <= 0) {
            return true;
        }
        for (final CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof CostPayLife payLife && !payLife.canPay(sa, player, false)) {
                return false;
            }
        }
        int minimumLife = player.isAI() && sa.hasParam("AILifeThreshold") ? Integer.parseInt(sa.getParam("AILifeThreshold")) : 1;
        if (player.cantLoseForZeroOrLessLife()) {
            minimumLife = 0;
        }
        return player.getLife() - lifeAlreadySpent - lifeCost >= minimumLife;
    }

    /**
     * <p>
     * getAIPlayableMana.
     * </p>
     *
     * @return a {@link java.util.List} object.
     */
    public static List<SpellAbility> getAIPlayableMana(Card c) {
        final List<SpellAbility> res = new ArrayList<>();
        for (final SpellAbility a : c.getManaAbilities()) {
            // the payment picks the color for a ChooseColor root, and a ChoosePlayer root chooses the payer
            final ApiType api = a.getApi();
            if (api != ApiType.Mana && api != ApiType.ManaReflected && api != ApiType.ChooseColor && api != ApiType.ChoosePlayer) {
                continue;
            }
            // a mana ability that itself costs mana is only usable if it's a filter
            final Cost cost = a.getPayCosts();
            if (cost.hasManaCost() && !isFilterManaAbility(a)) {
                continue;
            }

            if (a.getRestrictions() != null && a.getRestrictions().isInstantSpeed()) {
                continue;
            }

            if (!res.contains(a)) {
                if (cost.isReusuableResource() && !cost.hasManaCost()) {
                    res.add(0, a);
                } else {
                    res.add(res.size(), a);
                }
            }
        }
        return res;
    }

    /** The most mana the ability can add, using the best color if it chooses a color on resolution. */
    private static int mostManaGenerated(final SpellAbility ma) {
        final SpellAbility part = activeManaPart(ma);
        final AbilityManaPart mp = part.getManaPart();
        if (mp == null || !mp.choosesColorOnResolution(part)) {
            return part.amountOfManaGenerated(true);
        }
        return Arrays.stream(mp.amountsIfChosen(part)).max().orElse(0);
    }

    /**
     * Amount of mana that has to be paid to activate a mana ability.
     */
    private static int getManaToActivate(final SpellAbility ma) {
        final ManaCost manaCost = getManaCostToActivate(ma);
        return manaCost == null ? 0 : manaCost.getCMC();
    }

    static ManaCost getManaCostToActivate(final SpellAbility ma) {
        //TODO(correctness) this ignores cost modifiers, but might be too rare for the performance price
        final Cost cost = ma.getPayCosts();
        return cost == null || !cost.hasManaCost() ? null : cost.getCostMana().getMana();
    }

    /**
     * A "filter" mana ability produces at least as much mana as it costs, such as a Signet, a filter land or Chromatic Star.
     * Its only other costs are a tap or sacrificing a noncreature source.
     * These are the only mana abilities with a mana cost that the AI can pay for.
     */
    private static boolean isFilterManaAbility(final SpellAbility ma) {
        // an exhaust ability works only once per game
        if (ma.getApi() == ApiType.ManaReflected || ma.isExhaust()) {
            return false;
        }
        final Cost cost = ma.getPayCosts();
        final ManaCost manaCost = cost.getCostMana().getMana();
        if (manaCost.countX() > 0 || manaCost.getCMC() <= 0) {
            return false;
        }
        for (final CostPart part : cost.getCostParts()) {
            // the AI does not weigh what a sacrificed creature is worth
            final boolean sacrificesSelf = part instanceof CostSacrifice && part.payCostFromSource() && !ma.getHostCard().isCreature();
            if (!(part instanceof CostPartMana) && !(part instanceof CostTap) && !sacrificesSelf) {
                return false;
            }
        }
        final AbilityManaPart mp = activeManaPart(ma).getManaPart();
        if (mp == null || mp.isSpecialMana()) {
            return false;
        }
        return mostManaGenerated(ma) >= manaCost.getCMC();
    }

    /**
     * Matches list of creatures to shards in mana cost for convoking.
     *
     * @param cost      cost of convoked ability
     * @param list      creatures to be evaluated
     * @param artifacts
     * @param creatures
     * @return map between creatures and shards to convoke
     */
    public static Map<Card, ManaCostShard> getConvokeOrImproviseFromList(final ManaCost cost, List<Card> list, boolean artifacts, boolean creatures) {
        final Map<Card, ManaCostShard> convoke = new HashMap<>();
        Card convoked = null;
        if (creatures && !artifacts) {
            // Run for convoke but not improvise or waterbending
            for (ManaCostShard toPay : cost) {
                if (toPay.isSnow() || toPay.isColorless()) {
                    continue;
                }
                for (Card c : list) {
                    final int mask = c.getColor().getColor() & toPay.getColorMask();
                    if (mask != 0) {
                        convoked = c;
                        convoke.put(c, toPay);
                        break;
                    }
                }
                if (convoked != null) {
                    list.remove(convoked);
                }
                convoked = null;
            }
        }
        for (int i = 0; i < list.size() && i < cost.getGenericCost(); i++) {
            convoke.put(list.get(i), ManaCostShard.GENERIC);
        }
        return convoke;
    }
}

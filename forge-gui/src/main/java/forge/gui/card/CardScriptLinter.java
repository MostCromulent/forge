package forge.gui.card;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.EnumUtils;

import forge.StaticData;
import forge.card.CardType;
import forge.card.MagicColor;
import forge.card.mana.ManaCostShard;
import forge.game.ability.AbilityFactory;
import forge.game.ability.ApiType;
import forge.game.keyword.Keyword;
import forge.game.cost.Cost;
import forge.game.cost.CostPartMana;
import forge.game.replacement.ReplacementType;
import forge.game.staticability.StaticAbilityMode;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import forge.util.TextUtil;

/**
 * Lints a card script against the engine's own definitions: the API, trigger, replacement and static
 * enums, the params the engine reads ({@link CardScriptParams}), {@link AbilityFactory}'s sub-ability
 * keys, and the cost and mana parsers.
 *
 * ERROR means the engine ignores or fails on something; WARN means it is probably a mistake. Messages
 * are short "wrong → right" lines in Markdown, since the review workflow posts them as PR comments.
 */
public final class CardScriptLinter {

    private static final String TO = " → ";

    public enum Severity { ERROR, WARN }

    /**
     * A problem on a line; {@code token} is the offending text on that line, if any, and
     * {@code replacement} the text the linter suggests instead of it, if it names one.
     */
    public record Finding(int line, Severity severity, String code, String message, String token, String replacement) {
        public Finding(int line, Severity severity, String code, String message, String token) {
            this(line, severity, code, message, token, null);
        }

        @Override
        public String toString() {
            return line + ": [" + severity + "] " + code + " " + message;
        }
    }

    /** Line prefixes CardRules.Reader#parseLine understands. */
    private static final Set<String> PREFIXES = Set.of("Name", "ManaCost", "Types", "PT", "Loyalty",
        "Defense", "Colors", "Text", "Oracle", "K", "A", "T", "S", "R", "SVar", "AI", "DeckHints",
        "DeckNeeds", "DeckHas", "DeckRule", "AlternateMode", "Variant", "HandLifeModifier",
        "Draft", "CopyFaceFrom", "MeldPair", "FlavorName", "Lights", "SETCOLORID");
    private static final Map<String, String> PREFIX_BY_LOWER = new HashMap<>();
    static {
        PREFIXES.forEach(p -> PREFIX_BY_LOWER.put(p.toLowerCase(Locale.ROOT), p));
    }

    private enum Kind { ABILITY, TRIGGER, STATIC, REPLACEMENT }

    /** Params naming SVars that hold abilities, triggers, ...: comma lists. */
    private static final Map<String, Kind> SVAR_LISTS = Map.of(
        "Abilities", Kind.ABILITY, "Triggers", Kind.TRIGGER, "AddTriggers", Kind.TRIGGER,
        "StaticAbilities", Kind.STATIC, "AddStaticAbilities", Kind.STATIC, "ReplacementEffects", Kind.REPLACEMENT,
        "staticAbilities", Kind.STATIC, "Replacements", Kind.REPLACEMENT); // Animate's own spellings
    /** Params naming SVars the engine copies by name: comma lists, split without trimming. */
    private static final Set<String> SVAR_NAME_LISTS = Set.of("AddSVars", "sVars");
    /** Params naming a single SVar: the whole value is looked up. */
    private static final Set<String> SVAR_NAMES = Set.of("TriggersWhenSpent", "ExtraTurnDelayedTrigger",
        "ExtraTurnDelayedTriggerExecute", "ExtraPhaseDelayedTrigger", "ExtraPhaseDelayedTriggerExecute");
    /** The same, split on " & " by StaticAbilityContinuous. */
    private static final Map<String, Kind> SVAR_AMP_LISTS = Map.of(
        "AddAbility", Kind.ABILITY, "AddTrigger", Kind.TRIGGER, "AddStaticAbility", Kind.STATIC,
        "AddReplacementEffect", Kind.REPLACEMENT);
    private static final Set<String> AMP_LISTS = Set.of("AddAbility", "AddTrigger", "AddStaticAbility",
        "AddReplacementEffect", "AddTypes", "AddKeyword", "AddKeywords", "RemoveKeywords");
    private static final Set<String> DESC_KEYS = Set.of("SpellDescription", "TriggerDescription",
        "StackDescription", "Description");
    private static final Set<String> ZONES = Set.of("Battlefield", "Exile", "Graveyard", "Hand", "Library",
        "Command", "Stack");
    /** Values whose case the engine matches exactly, by the param they belong to. */
    private static final Map<String, Set<String>> CANONICAL = Map.of(
        "Defined", Set.of("Self", "Targeted", "Remembered", "Imprinted"), "Origin", ZONES, "Destination", ZONES);

    private static final Pattern DECLARER = Pattern.compile("AB|SP|DB|ST", Pattern.CASE_INSENSITIVE);
    private static final Pattern SVAR_NAME = Pattern.compile("[A-Za-z0-9_]+");
    private static final Pattern TRIGGERED = Pattern.compile("\\bTriggered[A-Za-z]+\\b");

    private final CardScriptParams params;

    public CardScriptLinter() {
        this(CardScriptParams.get());
    }

    public CardScriptLinter(CardScriptParams params) {
        this(params, defaultCardNames());
    }

    /** {@code cardNames} says whether a card or token name exists, for {@code named...}; null skips that check. */
    public CardScriptLinter(CardScriptParams params, Predicate<String> cardNames) {
        this.params = params;
        this.cardNames = cardNames;
        words = params.restrictionWords();
        vocabularies = new HashMap<>();
        if (words != null) {
            words.properties().forEach((kind, byHow) -> vocabularies.put(kind, new Vocabulary(byHow)));
        }
    }

    /**
     * One comma-separated piece of a restriction, parsed: {@code !Creature.YouCtrl+ControlledBy TriggeredTarget}
     * has the head Creature and the properties YouCtrl and ControlledBy (with the argument TriggeredTarget).
     * {@code text} is the whole piece and {@code first} the piece up to its first space, for a whole value such
     * as an SVar name or a constant the engine compares the value with (Nonbasic Land).
     */
    record Piece(String text, String first, String head, List<Prop> props) { }

    /** A property: the word, without its {@code !}, and the argument after a space, if any. */
    record Prop(String word, String argument) { }

    /** A restriction value as pieces, after any zone selector (ValidGraveyard Card.YouOwn) and leading {@code !}. */
    static List<Piece> parseRestriction(String value) {
        List<Piece> out = new ArrayList<>();
        for (String piece : value.split(",| & ")) {
            piece = piece.trim();
            if (ZONE_SELECTOR.matcher(piece).lookingAt()) {
                piece = piece.substring(piece.indexOf(' ') + 1).trim();
            }
            if (piece.startsWith("!")) {
                piece = piece.substring(1);
            }
            int space = piece.indexOf(' ');
            String first = space < 0 ? piece : piece.substring(0, space);
            int dot = first.indexOf('.');
            List<Prop> props = new ArrayList<>();
            // after the head's dot, + separates properties; a space starts a property's argument, and a nested
            // restriction in one (AttachedTo Creature.YouCtrl+named...) keeps its own words as properties too
            String rest = dot < 0 ? (space < 0 ? "" : piece.substring(space + 1)) : piece.substring(dot + 1);
            String[] parts = rest.isEmpty() ? new String[0] : rest.split("\\+");
            for (int i = dot < 0 ? 1 : 0; i < parts.length; i++) {
                String part = parts[i].startsWith("!") ? parts[i].substring(1) : parts[i];
                int at = part.indexOf(' ');
                props.add(new Prop(at < 0 ? part : part.substring(0, at), at < 0 ? "" : part.substring(at + 1)));
            }
            out.add(new Piece(piece, first, dot < 0 ? first : first.substring(0, dot), props));
        }
        return out;
    }

    /** The words restriction properties of one object kind are made of, as the engine compares them. */
    private static final class Vocabulary {
        /** Prefixes, longest first; "non" is a rule of its own (non + a type or colour), not a prefix. */
        final List<String> prefixes;
        /** Every whole word: exact matches, prefixes, and case-insensitive matches. */
        final Set<String> words = new HashSet<>();
        /** Words the engine compares with equalsIgnoreCase, lower-cased: any case matches. */
        final Set<String> caseless;

        Vocabulary(Map<String, Set<String>> byHow) {
            prefixes = byHow.getOrDefault("startsWith", Set.of()).stream()
                .map(String::trim).filter(p -> !p.isEmpty() && !p.equalsIgnoreCase("non"))
                .sorted(Comparator.comparingInt(String::length).reversed()).collect(Collectors.toList());
            words.addAll(byHow.getOrDefault("equals", Set.of()));
            words.addAll(byHow.getOrDefault("equalsIgnoreCase", Set.of()));
            words.addAll(prefixes);
            caseless = byHow.getOrDefault("equalsIgnoreCase", Set.of()).stream()
                .map(w -> w.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        }
    }

    private final CardScriptParams.RestrictionWords words;
    private final Predicate<String> cardNames;
    /** The names of the effects and tokens the script being linted makes. */
    private Set<String> createdNames = Set.of();
    private static final Pattern CREATED_NAME = Pattern.compile("\\bName\\$ ([^|\\n]+)");

    /** The loaded card database's names, or null before it loads. */
    private static Predicate<String> defaultCardNames() {
        StaticData data = StaticData.instance();
        return data == null ? null : n -> data.getCommonCards().contains(n) || data.getVariantCards().contains(n);
    }
    /** By object kind: card, player, spell. */
    private final Map<String, Vocabulary> vocabularies;
    /** What a keyword argument (withFlying) may start with: the engine's keywords. */
    private static final List<String> KEYWORDS = Keyword.getAllKeywords().stream().map(Keyword::toString)
        .filter(k -> !k.isEmpty()).collect(Collectors.toList());
    /** The colour words a property may be (Red, RedSource, nonRed), from the engine's colours. */
    private static final Set<String> COLOURS = Stream.of(MagicColor.Color.values())
        .map(c -> c.name().charAt(0) + c.name().substring(1).toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    /** A zone selector before a restriction: ValidGraveyard Card.YouOwn. */
    private static final Pattern ZONE_SELECTOR = Pattern.compile("Valid(All|" + Stream.of(ZoneType.values())
        .map(Enum::name).collect(Collectors.joining("|")) + ") ");

    public List<Finding> lint(String script) {
        List<Finding> out = new ArrayList<>();
        // what the card names itself (an effect or token made with Name$ Coolness Badge)
        createdNames = new HashSet<>();
        Matcher named = CREATED_NAME.matcher(script);
        while (named.find()) {
            createdNames.add(named.group(1).trim());
        }
        String[] lines = script.split("\r?\n", -1);
        // SVars belong to one face; ALTERNATE and SPECIALIZE start the next
        int start = 0;
        for (int i = 0; i <= lines.length; i++) {
            if (i == lines.length || lines[i].equals("ALTERNATE") || lines[i].startsWith("SPECIALIZE")) {
                new Face(lines, start, i, start == 0, out).lint();
                start = i + 1;
            }
        }
        out.sort(Comparator.comparingInt(Finding::line));
        return out;
    }

    /** One face of a card: lines [from, to). */
    private final class Face {
        private final String[] lines;
        private final int from, to;
        private final boolean front;
        private final List<Finding> out;
        private final Map<String, Integer> svars = new LinkedHashMap<>();
        private final Map<String, Kind> svarKinds = new HashMap<>();
        /** The rooms on this face's K:Dungeon: line, or null. */
        private List<String> rooms;

        Face(String[] lines, int from, int to, boolean front, List<Finding> out) {
            this.lines = lines;
            this.from = from;
            this.to = to;
            this.front = front;
            this.out = out;
        }

        void lint() {
            for (int i = from; i < to; i++) {
                String line = unwrapVariant(lines[i]);
                if (line.startsWith("SVar:")) {
                    String[] p = line.split(":", 3);
                    if (p.length == 3) {
                        svars.put(p[1], i + 1);
                    }
                } else if (line.startsWith("K:Dungeon:")) {
                    rooms = List.of(line.substring("K:Dungeon:".length()).split(","));
                }
                // an SVar named in Triggers$ holds a trigger, in StaticAbilities$ a static, ...
                for (Map.Entry<String, String> p : parse(bodyOf(line)).entrySet()) {
                    Kind k = SVAR_LISTS.getOrDefault(p.getKey(), SVAR_AMP_LISTS.get(p.getKey()));
                    if (k != null) {
                        for (String ref : p.getValue().split(",|\\s&\\s")) {
                            svarKinds.put(ref.trim(), k);
                        }
                    }
                }
            }

            boolean hasManaCost = false, isLand = false, hasTypes = false;
            for (int i = from; i < to; i++) {
                String line = lines[i];
                if (line.startsWith("ManaCost:")) {
                    hasManaCost = true;
                } else if (line.startsWith("Types:")) {
                    hasTypes = true;
                    isLand = line.contains("Land");
                }
                lintLine(line, i + 1);
            }
            if (front && hasTypes && !hasManaCost && !isLand) {
                add(from + 1, Severity.ERROR, "NO-MANACOST", "missing a `ManaCost` line", null);
            }

            for (Map.Entry<String, Integer> e : svars.entrySet()) {
                String body = unwrapVariant(lines[e.getValue() - 1]).split(":", 3)[2];
                if (kindOf(e.getKey(), body) != null && !isReferenced(e.getKey(), e.getValue() - 1)
                        && !params.isEngineSVar(e.getKey())) {
                    add(e.getValue(), Severity.WARN, "ORPHAN", "SVar `" + e.getKey() + "` is never referenced", e.getKey());
                }
            }
        }

        private void lintLine(String line, int ln) {
            if (line.isBlank() || line.startsWith("#")) {
                return;
            }
            int colon = line.indexOf(':');
            String prefix = colon > 0 ? line.substring(0, colon) : line.trim();
            String value = colon > 0 ? line.substring(colon + 1) : "";
            if (colon > 0 && value.startsWith(":")) {
                add(ln, Severity.ERROR, "LEX-PREFIX", "`" + prefix + "::`" + TO + "`" + prefix + ":`", prefix);
                return;
            }
            if (!PREFIXES.contains(prefix)) {
                String want = PREFIX_BY_LOWER.get(prefix.toLowerCase(Locale.ROOT));
                add(ln, Severity.ERROR, "LEX-PREFIX", want != null
                    ? "`" + prefix + ":`" + TO + "`" + want + ":`"
                    : "`" + prefix + ":`" + TO + "not a line the card reader knows", prefix);
                return;
            }
            if (line.contains("’")) {
                add(ln, Severity.WARN, "LEX-CURLY", "curly apostrophe `’`" + TO + "`'`", "’");
            }
            switch (prefix) {
                case "ManaCost" -> checkMana(value.trim(), ln);
                case "Types" -> checkTypes(value, ln);
                case "Variant" -> {
                    int c = value.indexOf(':');
                    if (c > 0) {
                        lintLine(value.substring(c + 1), ln);
                    }
                }
                case "A" -> checkParams(value, ln, Kind.ABILITY, true);
                case "T" -> checkParams(value, ln, Kind.TRIGGER, false);
                case "S" -> checkParams(value, ln, Kind.STATIC, false);
                case "R" -> checkParams(value, ln, Kind.REPLACEMENT, false);
                case "SVar" -> {
                    String[] p = value.split(":", 2);
                    Kind k = p.length == 2 ? kindOf(p[0], p[1]) : null;
                    if (k != null) {
                        checkParams(p[1], ln, k, false);
                    }
                }
                case "K" -> {
                    if (value.startsWith("Chapter:")) {
                        String[] p = value.split(":");
                        for (String ch : p.length > 2 ? p[2].split(",") : new String[0]) {
                            checkRef("Chapter", ch.trim(), ln);
                        }
                    } else if (value.startsWith("Dungeon:")) {
                        // CardFactoryUtil builds each room from its SVar; a missing one fails the card
                        for (String room : value.substring("Dungeon:".length()).split(",")) {
                            checkName("K:Dungeon:", room, ln);
                        }
                    }
                }
                default -> { }
            }
        }

        /** What an SVar holds, or null for a plain value such as {@code Count$...}. */
        private Kind kindOf(String svar, String body) {
            Map<String, String> p = parse(body);
            if (p.keySet().stream().anyMatch(k -> DECLARER.matcher(k).matches())) {
                return Kind.ABILITY;
            } else if (p.containsKey("Event")) {
                return Kind.REPLACEMENT;
            } else if (p.containsKey("Mode")) {
                Kind referenced = svarKinds.get(svar);
                if (referenced == Kind.TRIGGER || referenced == Kind.STATIC) {
                    return referenced;
                }
                // unreferenced and no Execute: settings the engine looks up by name (AIRollPlanarDieParams)
                return p.containsKey("Execute") ? Kind.TRIGGER : null;
            }
            return null;
        }

        private void checkParams(String body, int ln, Kind kind, boolean activated) {
            if (Pattern.compile("\\S\\||\\|\\S").matcher(body).find()) {
                add(ln, Severity.WARN, "LEX-PIPE", "add a space around the `|` separator", "|");
            }
            if (body.contains("$  ")) {
                add(ln, Severity.WARN, "LEX-DBLSPACE", "double space after `$`", "$  ");
            }
            Map<String, String> seen = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            Map<String, String> keys = new LinkedHashMap<>();
            for (String piece : body.split("\\|")) {
                int d = piece.indexOf('$');
                String key = (d < 0 ? piece : piece.substring(0, d)).trim();
                String val = d < 0 ? "" : piece.substring(d + 1).trim();
                if (key.isEmpty()) {
                    if (d >= 0) {
                        add(ln, Severity.ERROR, "LEX-DOLLAR", "`" + piece.trim() + "`" + TO + "no param name before `$`", piece.trim());
                    }
                    continue;
                }
                if (seen.containsKey(key)) {
                    boolean same = seen.get(key).equals(val);
                    add(ln, same ? Severity.WARN : Severity.ERROR, "DUP-PARAM", same
                        ? "duplicate `" + key + "$`"
                        : "duplicate `" + key + "$`" + TO + "the engine keeps `" + val + "`, drops `" + seen.get(key) + "`", key);
                }
                seen.put(key, val);
                // without a $, the engine takes the whole piece as a param with an empty value
                if (d < 0 && !params.isKnown(key)) {
                    add(ln, Severity.ERROR, "LEX-DOLLAR", "`" + key + "`" + TO + "no `$`, so nothing reads it", key);
                    continue;
                } else if (d < 0) {
                    add(ln, Severity.WARN, "LEX-DOLLAR", "`" + key + "`" + TO + "`" + key + "$ ...` (without `$` it is set with an empty value)", key);
                }
                keys.put(key, val);
                if (d >= 0 && DESC_KEYS.contains(key) && !val.isEmpty() && !piece.substring(d + 1).startsWith(" ")) {
                    add(ln, Severity.WARN, "LEX-NOSPACE", "add a space after `" + key + "$`", key);
                }
            }

            // what handles the line: an API, a trigger mode, a replacement event or static modes
            String declarer = keys.keySet().stream().filter(k -> DECLARER.matcher(k).matches()).findFirst().orElse(null);
            String mode = seen.getOrDefault("Mode", "");
            ApiType api = null;
            TriggerType trigger = null;
            ReplacementType event = null;
            if (kind == Kind.ABILITY) {
                if (declarer == null) {
                    add(ln, Severity.ERROR, "API-UNKNOWN", "ability has no `AB$`, `SP$` or `DB$`", null);
                } else {
                    String name = keys.get(declarer);
                    api = parseEnum(() -> ApiType.smartValueOf(name), ln, declarer + "$ " + name);
                }
                if (api == ApiType.ImmediateTrigger) {
                    trigger = TriggerType.Immediate;
                } else if (api == ApiType.DelayedTrigger && !mode.isEmpty()) {
                    trigger = parseEnum(() -> TriggerType.smartValueOf(mode), ln, "Mode$ " + mode);
                }
            } else if (kind == Kind.TRIGGER) {
                trigger = parseEnum(() -> TriggerType.smartValueOf(mode), ln, "Mode$ " + mode);
            } else if (kind == Kind.REPLACEMENT) {
                String name = seen.getOrDefault("Event", "");
                event = parseEnum(() -> ReplacementType.smartValueOf(name), ln, "Event$ " + name);
            } else if (!mode.isEmpty()) {
                for (String m : mode.split("[, ]+")) {
                    parseEnum(() -> StaticAbilityMode.smartValueOf(m), ln, "Mode$ " + m);
                }
            }

            for (Map.Entry<String, String> p : keys.entrySet()) {
                if (!p.getKey().equals(declarer)) {
                    checkKey(p.getKey(), ln, kind, api, trigger, event);
                    checkValue(p.getKey(), p.getValue(), ln, api);
                    if (params.isRestriction(p.getKey(), api, trigger, event, kind == Kind.STATIC)) {
                        checkRestriction(p.getKey(), p.getValue(), ln);
                    } else if (params.isDefined(p.getKey(), api, trigger, event, kind == Kind.STATIC)) {
                        checkDefined(p.getKey(), p.getValue(), ln);
                    }
                }
            }

            if (api != null) {
                for (List<String> group : params.requiredParams(api)) {
                    if (group.stream().noneMatch(keys::containsKey)) {
                        add(ln, Severity.ERROR, "MISSING-KEY", "`" + api + "` needs `" + String.join("$` or `", group) + "$`", null);
                    }
                }
            }
            if (activated && TRIGGERED.matcher(body).find()) {
                add(ln, Severity.ERROR, "TRIG-CTX", "trigger-only reference on an `A:` line (an activated ability has no trigger)", null);
            }
            if (activated && seen.getOrDefault("Cost", "").contains("LOYALTY")
                    && !"True".equalsIgnoreCase(seen.get("Planeswalker"))) {
                add(ln, Severity.ERROR, "LOYALTY", "loyalty ability needs `Planeswalker$ True`", null);
            }
        }

        private void checkKey(String key, int ln, Kind kind, ApiType api, TriggerType trigger, ReplacementType event) {
            Set<String> accepted = switch (kind) {
                case ABILITY -> api == null ? null : withTrigger(params.forApi(api), trigger);
                case TRIGGER -> trigger == null ? null : params.forTrigger(trigger);
                case REPLACEMENT -> event == null ? null : params.forReplacement(event);
                case STATIC -> params.forStatic();
            };
            if (accepted == null) {
                return; // this handler doesn't declare its params yet
            }
            String by = api != null ? api.toString() : trigger != null ? "trigger " + trigger
                : event != null ? "replacement " + event : "static abilities";
            String k = "`" + key + "$`";
            if (accepted.contains(key) || params.isInverted(key)) {
                if (params.isInternal(key)) {
                    add(ln, Severity.WARN, "INTERNAL-KEY", k + TO + "set by the engine, not by scripts", key);
                }
            } else if (params.isKnown(key) || !params.isComplete()) {
                add(ln, Severity.WARN, "WRONG-KEY", k + TO + "not used by " + by, key);
            } else if (params.correctCase(key) != null) {
                add(ln, Severity.ERROR, "KEY-CASE", k + TO + "`" + params.correctCase(key) + "$` (params are case-sensitive)", key);
            } else if (suggestion(key, accepted) != null) {
                add(ln, Severity.ERROR, "KEY-TYPO", k + TO + "`" + suggestion(key, accepted) + "$`", key);
            } else {
                add(ln, Severity.ERROR, "UNKNOWN-KEY", k + TO + "not a param the engine reads", key);
            }
        }

        /**
         * A param one edit away that this line's handler reads and that starts the same: a typo rarely
         * hits the first letter, so Host$ isn't taken for Cost$.
         */
        private String suggestion(String key, Set<String> accepted) {
            return params.similar(key).stream()
                .filter(p -> accepted.contains(p) && p.charAt(0) == key.charAt(0))
                .findFirst().orElse(null);
        }

        /** DelayedTrigger and ImmediateTrigger abilities also carry the params of the trigger they create. */
        private Set<String> withTrigger(Set<String> accepted, TriggerType trigger) {
            Set<String> triggerParams = trigger == null ? null : params.forTrigger(trigger);
            if (accepted == null || triggerParams == null) {
                return accepted;
            }
            Set<String> out = new HashSet<>(accepted);
            out.addAll(triggerParams);
            return out;
        }

        private void checkValue(String key, String val, int ln, ApiType api) {
            if (AbilityFactory.additionalAbilityKeys.contains(key) || key.equals("SubAbility") || key.equals("ReplaceWith")) {
                checkRef(key, val, ln);
            }
            if (key.equals("Choices") && AbilityFactory.CHOICE_APIS.contains(api)) {
                for (String c : val.split(",")) {
                    checkRef(key, c.trim(), ln);
                }
            }
            if (SVAR_LISTS.containsKey(key)) {
                if (val.contains(" & ")) {
                    add(ln, Severity.ERROR, "LEX-DELIM", "`" + key + "$` is split on `,`, not ` & `", val);
                }
                for (String r : val.split(",")) {
                    checkRef(key, r.trim(), ln);
                }
            }
            if (SVAR_AMP_LISTS.containsKey(key)) {
                for (String r : val.split(" & ")) {
                    checkRef(key, r.trim(), ln);
                }
            }
            if (SVAR_NAME_LISTS.contains(key)) {
                for (String r : val.split(",")) {
                    checkName(key + "$", r, ln);
                }
            }
            if (SVAR_NAMES.contains(key)) {
                checkName(key + "$", val, ln);
            }
            if (key.equals("NextRoom")) {
                for (String r : val.split(",")) {
                    if (rooms == null) {
                        checkName(key + "$", r, ln);
                    } else if (!rooms.contains(r)) {
                        add(ln, Severity.ERROR, "REF-UNDEF", "`" + key + "$ " + r + "`" + TO + "not a room on the `K:Dungeon:` line", r);
                    }
                }
            }
            // a ':' means a parameterized keyword (Protection:...), whose value carries commas itself
            if (AMP_LISTS.contains(key) && val.contains(",") && !val.contains(":")) {
                add(ln, Severity.ERROR, "LEX-DELIM", "`" + key + "$` is split on ` & `, not `,`", val);
            }
            if (CANONICAL.containsKey(key)) {
                String head = val.split(" ")[0];
                for (String c : CANONICAL.get(key)) {
                    if (c.equalsIgnoreCase(head) && !c.equals(head)) {
                        add(ln, Severity.ERROR, "CASE", "`" + key + "$ " + head + "`" + TO + "`" + key + "$ " + c + "` (case-sensitive)", head);
                    }
                }
            }
            if (key.equals("SpellDescription") && val.matches("\\{[^}]+\\}:.*")) {
                add(ln, Severity.WARN, "DESC-COST", "`SpellDescription$` restates the activation cost", null);
            }
            if (key.equals("Cost")) {
                checkCost(val, ln);
            }
        }

        /**
         * Each word of a restriction such as {@code Creature.YouCtrl+nonToken} must be one the engine matches. An
         * unknown one silently fails: a card property falls through to a type check, a player property to false.
         */
        private void checkRestriction(String key, String val, int ln) {
            // subtypes load with the card database; before that, every type word would look unknown
            if (!CardType.Constant.LOADED.isSet()) {
                return;
            }
            CardScriptParams.RestrictionParams r = params.restrictionParams();
            Set<String> special = r.comparedValues().getOrDefault(key, Set.of());
            boolean defined = r.definedKinds().containsKey(key);
            for (Piece piece : parseRestriction(val)) {
                String first = piece.first();
                // an amount (2, Count$CardPower) is never a restriction: the engine reads one here in another branch
                if (first.isEmpty() || svars.containsKey(first) || first.equals("X") || first.matches("-?\\d+") || first.contains("$")
                        || isSpecial(first, special)
                        || isSpecial(piece.text(), special)) {
                    continue;
                }
                Set<String> kinds = kindsOf(piece.head(), defined);
                // a bare property (UnlessDefender$ controlsCreature.untapped) is matched with hasProperty, without a head
                if (kinds.isEmpty() && isProperty(first, vocabularies.keySet())) {
                    continue;
                }
                if (kinds.isEmpty()) {
                    checkHead(key, piece.head(), defined, ln);
                    kinds = vocabularies.keySet();
                }
                for (Prop prop : piece.props()) {
                    checkProperty(key, prop, special, kinds, ln);
                }
            }
        }

        private void checkProperty(String key, Prop p, Set<String> special, Set<String> kinds, int ln) {
            String prop = p.word();
            if (prop.isEmpty() || special.contains(prop) || isProperty(prop, kinds)) {
                String bad = badComparator(prop, kinds);
                if (bad != null) {
                    add(ln, Severity.ERROR, "VALUE-TYPO", "`" + prop + "`" + TO + (bad.length() == 2 ? "`" + bad + "` isn't a comparison"
                        : "needs a comparison and an amount, such as `" + longestPrefix(prop, kinds) + "LE3`") + ": use "
                        + String.join(", ", new TreeSet<>(words.comparators())), prop);
                } else {
                    checkArgument(p, kinds, ln);
                }
                return;
            }
            Set<String> known = new HashSet<>();
            kinds.forEach(k -> known.addAll(vocabularies.get(k).words));
            // non works with types and colours only: nonToken reads as "not of type Token", true of every card
            if (prop.startsWith("non") && prop.length() > 3) {
                String rest = prop.substring(3);
                String word = known.stream().filter(w -> w.equalsIgnoreCase(rest)).sorted().findFirst().orElse(null);
                if (word != null) {
                    out.add(new Finding(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + prop + "`" + TO + "`!" + word
                        + "` (non only works with types and colours)", prop, "!" + word));
                    return;
                }
            }
            String fix = known.stream().filter(w -> w.equalsIgnoreCase(prop)).sorted().findFirst().orElse(null);
            if (fix != null) {
                out.add(new Finding(ln, Severity.ERROR, "VALUE-CASE", "`" + prop + "`" + TO + "`" + fix + "` (case-sensitive)", prop, fix));
                return;
            }
            List<String> near = known.stream()
                .filter(w -> w.length() > 2 && w.charAt(0) == prop.charAt(0) && CardScriptParams.oneEditApart(prop, w))
                .sorted().collect(Collectors.toList());
            if (near.size() == 1) {
                out.add(new Finding(ln, Severity.ERROR, "VALUE-TYPO", "`" + prop + "`" + TO + "`" + near.get(0) + "`", prop, near.get(0)));
            } else if (near.size() > 1) {
                // with several close words the linter can't know which was meant
                add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + prop + "`" + TO + "`" + String.join("` or `", near) + "`?", prop);
            } else {
                add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + prop + "`" + TO + "not a property the engine matches in `" + key + "$`", prop);
            }
        }

        /**
         * The argument of a prefix property, by what the engine parses it as: a zone (inZoneGraveyard, which the
         * engine fails on if unknown), a keyword the card's keywords must start with (withFlying), or an amount after
         * a comparator (cmcLE3: a number, X, or an SVar on this face).
         */
        private void checkArgument(Prop p, Set<String> kinds, int ln) {
            String word = p.word();
            String prefix = longestPrefix(word, kinds);
            String kind = prefix == null ? null : words.argumentKinds().get(prefix);
            // cmcEven is a word of its own, not cmc with an argument
            if (kind == null || !word.equals(prefix) && kinds.stream().anyMatch(k -> vocabularies.get(k).words.contains(word))) {
                return;
            }
            String arg = word.substring(prefix.length()) + (p.argument().isEmpty() ? "" : " " + p.argument());
            if (words.comparisonPrefixes().contains(prefix) && arg.length() >= 2 && words.comparators().contains(arg.substring(0, 2))) {
                arg = arg.substring(2);
            }
            // a word the engine compares the argument with: cmcEQChosen
            String a0 = arg;
            if (words.argumentWords().getOrDefault(prefix, Set.of()).stream().anyMatch(a0::startsWith)) {
                return;
            }
            switch (kind) {
                case "zone" -> {
                    String a = arg.trim();                               // smartValueOf trims: inRealZone Graveyard
                    if (a.equals("All") || Stream.of(ZoneType.values()).anyMatch(z -> z.name().equalsIgnoreCase(a))) {
                        return;
                    }
                    List<String> near = Stream.of(ZoneType.values()).map(Enum::name)
                        .filter(z -> CardScriptParams.oneEditApart(a.toLowerCase(Locale.ROOT), z.toLowerCase(Locale.ROOT)))
                        .collect(Collectors.toList());
                    out.add(new Finding(ln, Severity.ERROR, "VALUE-TYPO", "`" + word + "`" + TO + (near.size() == 1
                        ? "`" + prefix + near.get(0) + "`" : "`" + a + "` isn't a zone"), word, near.size() == 1 ? prefix + near.get(0) : null));
                }
                case "keyword" -> {
                    String a = arg;
                    // the engine matches a keyword by its start (withFlyin finds Flying); a parameterized one
                    // continues after a space or colon (Protection from red, Landwalk:Island)
                    if (a.isEmpty() || KEYWORDS.stream().anyMatch(k -> k.startsWith(a) || a.startsWith(k + " ") || a.startsWith(k + ":"))) {
                        return;
                    }
                    List<String> near = KEYWORDS.stream().filter(k -> CardScriptParams.oneEditApart(a, k)).collect(Collectors.toList());
                    add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + word + "`" + TO + (near.size() == 1
                        ? "`" + prefix + near.get(0) + "`?" : "`" + a + "` doesn't start any keyword"), word);
                }
                case "name" -> {
                    // the engine reads ; as , and _ as a space (named...Lightning_Bolt)
                    String name = arg.trim().replace(';', ',').replace('_', ' ');
                    if (cardNames == null || name.isEmpty() || cardNames.test(name) || createdNames.contains(name)) {
                        return;
                    }
                    add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + word + "`" + TO + "no card or token is named `" + name + "`", word);
                }
                case "amount" -> {
                    // calculateAmount takes a number, an SVar (which may be set at runtime: RollDice's OtherSVar$), or
                    // an expression such as Count$CardPower
                    if (arg.isEmpty() || arg.matches("-?\\d+|[A-Z][A-Za-z0-9]*") || arg.contains("$")) {
                        return;
                    }
                    add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + word + "`" + TO + "`" + arg + "` isn't a number, an SVar or an amount", word);
                }
                default -> { }
            }
        }

        /** The longest property prefix of these kinds that a word starts with, or null. */
        private String longestPrefix(String word, Set<String> kinds) {
            String best = null;
            for (String kind : kinds) {
                for (String prefix : vocabularies.get(kind).prefixes) {
                    if (word.startsWith(prefix) && (best == null || prefix.length() > best.length())) {
                        best = prefix;
                    }
                }
            }
            return best;
        }

        /**
         * A defined object such as {@code Remembered.Creature,Artifact} or {@code Valid Creature.YouCtrl}: the word must
         * be one the engine resolves (an unknown one resolves to nothing), a Valid form holds a restriction, and the
         * properties after the dot filter what it resolves to, as restrictions on a card or player.
         */
        private void checkDefined(String key, String val, int ln) {
            if (!CardType.Constant.LOADED.isSet()) {
                return;
            }
            Set<String> kinds = params.restrictionParams().definedKinds().get(key);
            String filterHead = kinds.contains("card") && kinds.contains("player") ? "Any"
                : kinds.contains("player") ? "Player" : kinds.contains("spell") ? "SpellAbility" : "Card";
            Set<String> special = params.restrictionParams().comparedValues().getOrDefault(key, Set.of());
            for (String part : val.split(" & ")) {
                part = part.trim();
                // a value the engine compares with first (GainControl$ True), or an amount
                if (part.isEmpty() || svars.containsKey(part) || isSpecial(part, special) || part.matches("-?\\d+") || part.contains("$")) {
                    continue;
                }
                if (part.startsWith("Valid")) {
                    int space = part.indexOf(' ');
                    if (space > 0) {
                        checkRestriction(key, part.substring(space + 1), ln);
                    }
                    continue;
                }
                int dot = part.indexOf('.');
                String head = dot < 0 ? part : part.substring(0, dot);
                checkDefinedWord(key, head, kinds, ln);
                if (dot >= 0) {
                    for (String filter : part.substring(dot + 1).split(",")) {
                        checkRestriction(key, filterHead + "." + filter, ln);
                    }
                }
            }
        }

        /**
         * A defined word: whole, one the engine reads as a prefix (TriggeredCard) or suffix (BottomOfLibrary), or a head
         * of the kinds it resolves to. A context selector before it (Spawner>TriggeredCard) is the engine's too.
         */
        private void checkDefinedWord(String key, String word, Set<String> kinds, int ln) {
            String h = word;
            for (boolean stripped = true; stripped; ) {
                stripped = false;
                for (String p : words.definedPrefixes()) {
                    if (p.endsWith(">") && h.startsWith(p)) {
                        h = h.substring(p.length());
                        stripped = true;
                    }
                }
            }
            String head = h;
            if (head.isEmpty() || words.defined().contains(head) || words.definedPrefixes().stream().anyMatch(head::startsWith)
                    || words.definedSuffixes().stream().anyMatch(head::endsWith)
                    || kinds.stream().anyMatch(k -> words.heads().getOrDefault(k, Set.of()).contains(head))
                    || head.matches("-?\\d+") || svars.containsKey(head)) {
                return;
            }
            String fix = words.defined().stream().filter(w -> w.equalsIgnoreCase(head)).findFirst().orElse(null);
            if (fix != null) {
                // CANONICAL already reports the case of the values it lists
                if (!CANONICAL.containsKey(key)) {
                    out.add(new Finding(ln, Severity.ERROR, "VALUE-CASE", "`" + head + "`" + TO + "`" + fix + "` (case-sensitive)", head, fix));
                }
                return;
            }
            List<String> near = words.defined().stream()
                .filter(w -> w.length() > 2 && w.charAt(0) == head.charAt(0) && CardScriptParams.oneEditApart(head, w))
                .sorted().collect(Collectors.toList());
            if (near.size() == 1) {
                out.add(new Finding(ln, Severity.ERROR, "VALUE-TYPO", "`" + head + "`" + TO + "`" + near.get(0) + "`", head, near.get(0)));
            } else {
                add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + head + "`" + TO + (near.isEmpty()
                    ? "not an object the engine resolves in `" + key + "$`" : "`" + String.join("` or `", near) + "`?"), head);
            }
        }

        /** A property the engine matches for one of these object kinds: a word it compares, a type or colour, or non + a type or colour. */
        private boolean isProperty(String p, Set<String> kinds) {
            if (p.isEmpty()) {
                return false;
            }
            if (isType(p)) {
                return true;
            }
            for (String kind : kinds) {
                Vocabulary v = vocabularies.get(kind);
                if (v.words.contains(p) || v.caseless.contains(p.toLowerCase(Locale.ROOT)) || v.prefixes.stream().anyMatch(p::startsWith)) {
                    return true;
                }
            }
            if (p.startsWith("non") && p.length() > 3) {
                String rest = p.substring(3);
                return isType(rest) || COLOURS.contains(rest.endsWith("Source") ? rest.substring(0, rest.length() - 6) : rest);
            }
            return COLOURS.contains(p.endsWith("Source") ? p.substring(0, p.length() - 6) : p);
        }

        /**
         * After a prefix the engine reads a comparison after ({@code cmcLE3}), a comparator and an amount must follow;
         * the comparator found instead, or "" when it or the amount is missing. Words of their own (cmcEven) pass.
         */
        private String badComparator(String p, Set<String> kinds) {
            String prefix = longestPrefix(p, kinds);
            if (prefix == null || !words.comparisonPrefixes().contains(prefix) || p.equals(prefix)
                    || kinds.stream().anyMatch(k -> vocabularies.get(k).words.contains(p))) {
                return null;
            }
            String rest = p.substring(prefix.length());
            if (words.argumentWords().getOrDefault(prefix, Set.of()).stream().anyMatch(rest::startsWith)) {
                return null;                                                // cmcChosen...
            }
            if (rest.length() < 3) {
                return rest;
            }
            return words.comparators().contains(rest.substring(0, 2)) ? null : rest.substring(0, 2);
        }

        /**
         * The object kinds a head names, whose properties may follow it: card for types and card heads, player or
         * spell for theirs, every kind for a defined object. Empty if the head isn't one.
         */
        private Set<String> kindsOf(String head, boolean defined) {
            Set<String> kinds = new HashSet<>();
            if (head.isEmpty()) {
                return vocabularies.keySet();
            }
            words.heads().forEach((kind, heads) -> {
                if (heads.contains(head)) {
                    kinds.add(kind);
                }
            });
            if (isType(head)) {
                kinds.add("card");
            }
            // a spell's properties fall back to its card's (SpellAbilityProperty)
            if (kinds.contains("spell")) {
                kinds.add("card");
            }
            // a param the engine also resolves as a defined object takes those words, matched by prefix too
            if (kinds.isEmpty() && defined && (words.defined().contains(head)
                    || words.defined().stream().anyMatch(d -> d.length() >= 6 && head.startsWith(d)))) {
                kinds.addAll(vocabularies.keySet());
            }
            kinds.retainAll(vocabularies.keySet());
            return kinds;
        }

        /** A value the engine compares this param's own value with; one ending in '.' (Defined.) starts the value. */
        private static boolean isSpecial(String piece, Set<String> special) {
            return special.contains(piece) || special.stream().anyMatch(s -> s.endsWith(".") && piece.startsWith(s));
        }

        /** An unknown head: an error with the one type, head or defined word it is one edit from, else a warning. */
        private void checkHead(String key, String head, boolean defined, int ln) {
            Set<String> known = new TreeSet<>();
            Stream.of(CardType.getAllCardTypes(), EnumUtils.getEnumMap(CardType.Supertype.class).keySet(), CardType.getSortedSubTypes())
                .forEach(known::addAll);
            words.heads().values().forEach(known::addAll);
            if (defined) {
                known.addAll(words.defined());
            }
            List<String> near = known.stream()
                .filter(w -> w.length() > 2 && w.charAt(0) == head.charAt(0) && CardScriptParams.oneEditApart(head, w))
                .collect(Collectors.toList());
            if (near.size() == 1) {
                out.add(new Finding(ln, Severity.ERROR, "VALUE-TYPO", "`" + head + "`" + TO + "`" + near.get(0) + "`", head, near.get(0)));
            } else {
                add(ln, Severity.WARN, "VALUE-UNKNOWN", "`" + head + "`" + TO + (near.isEmpty()
                    ? "not a type or object the engine matches in `" + key + "$`" : "`" + String.join("` or `", near) + "`?"), head);
            }
        }

        /**
         * A type, as CardType#hasStringType reads it: core types and supertypes ignore the first letter's case, and
         * creature types the first letter of each hyphenated part.
         */
        private static boolean isType(String w) {
            if (CardType.isASubType(w)) {
                return true;
            }
            String c = Character.toUpperCase(w.charAt(0)) + w.substring(1);
            if (CardType.CoreType.isValidEnum(c) || CardType.Supertype.isValidEnum(c)) {
                return true;
            }
            StringBuilder mixed = new StringBuilder();
            for (String part : w.split("-", -1)) {
                mixed.append(mixed.length() > 0 ? "-" : "").append(part.isEmpty() ? part : Character.toUpperCase(part.charAt(0)) + part.substring(1));
            }
            return CardType.isACreatureType(mixed.toString());
        }

        private void checkRef(String key, String val, int ln) {
            if (SVAR_NAME.matcher(val).matches() && !svars.containsKey(val)) {
                add(ln, Severity.ERROR, "REF-UNDEF", "`" + key + "$ " + val + "`" + TO + "no such SVar on this face", val);
            }
        }

        /** An SVar the engine looks up by exactly this name, untrimmed; {@code where} is the param or line naming it. */
        private void checkName(String where, String name, int ln) {
            if (!name.isEmpty() && !svars.containsKey(name)) {
                add(ln, Severity.ERROR, "REF-UNDEF", "`" + where + " " + name + "`" + TO + "no such SVar on this face", name);
            }
        }

        /** Each part must be a cost the engine parses, or mana; anything else silently becomes free. */
        private void checkCost(String cost, int ln) {
            for (String part : TextUtil.splitWithParenthesis(cost, ' ', '<', '>')) {
                if (part.isEmpty() || part.equals("Mandatory") || part.startsWith("XMin") || svars.containsKey(part)) {
                    continue; // an SVar name is an amount of generic mana
                }
                boolean isCostPart;
                try {
                    // an unknown part falls through to plain CostPartMana; Mana<> and subclasses are real parts
                    isCostPart = part.startsWith("Mana<") || new Cost(part, true).getCostParts().stream()
                        .anyMatch(cp -> cp.getClass() != CostPartMana.class);
                } catch (RuntimeException e) {
                    add(ln, Severity.ERROR, "COST", "`" + part + "`" + TO + "the cost doesn't parse", part);
                    continue;
                }
                if (!isCostPart && !isManaToken(part)) {
                    add(ln, Severity.ERROR, "COST", "`" + part + "`" + TO + "not a cost the engine knows (paid as nothing)", part);
                }
            }
        }

        private void checkMana(String cost, int ln) {
            if (cost.equalsIgnoreCase("no cost")) {
                return;
            }
            for (String tok : cost.split(" +")) {
                if (!isManaToken(tok)) {
                    add(ln, Severity.ERROR, "MANA", "`" + tok + "`" + TO + "not a mana symbol", tok);
                }
            }
        }

        /** A miscased or one-letter-off type is an error; any other word the type lists lack is a warning. */
        private void checkTypes(String types, int ln) {
            // the type lists load with the card database; before that, every subtype would look unknown
            if (!CardType.Constant.LOADED.isSet()) {
                return;
            }
            // parse as the engine does: it matches multi-word types first, and files every word it doesn't know as a subtype
            for (String t : CardType.parse(types.trim(), false).getSubtypes()) {
                if (CardType.isASubType(t)) {
                    continue;
                }
                String fix = Stream.of(CardType.getAllCardTypes(), EnumUtils.getEnumMap(CardType.Supertype.class).keySet(), CardType.getSortedSubTypes())
                    .flatMap(Collection::stream)
                    .filter(k -> k.equalsIgnoreCase(t) || (k.charAt(0) == t.charAt(0) && CardScriptParams.oneEditApart(t, k)))
                    .findFirst().orElse(null);
                if (fix != null) {
                    add(ln, Severity.ERROR, "TYPE-TYPO", "`" + t + "`" + TO + "`" + fix + "`", t);
                } else {
                    add(ln, Severity.WARN, "TYPE-UNKNOWN", "`" + t + "`" + TO + "not in the type lists", t);
                }
            }
        }

        /** Referenced from some other line of this face. */
        private boolean isReferenced(String svar, int ownLine) {
            Pattern word = Pattern.compile("\\b" + Pattern.quote(svar) + "\\b");
            for (int i = from; i < to; i++) {
                if (i != ownLine && word.matcher(lines[i]).find()) {
                    return true;
                }
            }
            return false;
        }

        private <T> T parseEnum(Supplier<T> parser, int ln, String what) {
            try {
                T t = parser.get();
                if (t != null) {
                    return t;
                }
            } catch (RuntimeException e) {
                // reported below
            }
            add(ln, Severity.ERROR, "API-UNKNOWN", "`" + what + "`" + TO + "unknown API or mode", what.substring(what.indexOf(' ') + 1));
            return null;
        }

        private void add(int ln, Severity s, String code, String msg, String token) {
            out.add(new Finding(ln, s, code, msg, token));
        }
    }

    /** The line a {@code Variant:Name:} line wraps, or the line itself. */
    private static String unwrapVariant(String line) {
        if (!line.startsWith("Variant:")) {
            return line;
        }
        int c = line.indexOf(':', "Variant:".length());
        return c < 0 ? line : line.substring(c + 1);
    }

    /** The key/value body of an A/T/S/R/SVar line, or "". */
    private static String bodyOf(String line) {
        if (line.startsWith("SVar:")) {
            String[] p = line.split(":", 3);
            return p.length == 3 ? p[2] : "";
        }
        return line.length() > 2 && line.charAt(1) == ':' && "ATSR".indexOf(line.charAt(0)) >= 0 ? line.substring(2) : "";
    }

    private static Map<String, String> parse(String body) {
        Map<String, String> out = new TreeMap<>();
        for (String piece : body.split("\\|")) {
            int d = piece.indexOf('$');
            if (d > 0) {
                out.put(piece.substring(0, d).trim(), piece.substring(d + 1).trim());
            }
        }
        return out;
    }

    /**
     * A generic amount, or a shard the engine knows. The shard parser ORs the letters together, so a
     * repeated letter ('WW') would silently collapse into one shard.
     */
    static boolean isManaToken(String tok) {
        if (tok.matches("\\d+")) {
            return true;
        }
        if (!tok.matches("[WUBRGCSXP2/]+") || ManaCostShard.parseNonGeneric(tok) == null) {
            return false;
        }
        Set<Character> seen = new HashSet<>();
        for (char c : tok.toCharArray()) {
            if (c != '/' && !seen.add(c)) {
                return false;
            }
        }
        return true;
    }
}

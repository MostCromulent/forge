package forge.gui.card;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

import forge.game.ability.ApiType;
import forge.game.replacement.ReplacementType;
import forge.game.trigger.TriggerType;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgeConstants;

/**
 * The valid param values: which params hold a restriction or a defined object, and the words those are made of.
 * The bytecode scan generates them; they are kept in res/lists/card-script-values.txt, one sorted section per set,
 * so a change to them is a readable diff. A test fails when the file and the scan disagree.
 */
public record CardScriptValues(CardScriptParams.RestrictionParams params, CardScriptParams.RestrictionWords words) {

    /** The committed file, or null where it can't be read (before the GUI starts, or without the res folder). */
    static CardScriptValues load() {
        if (GuiBase.getInterface() == null) {
            return null;
        }
        File file = new File(ForgeConstants.CARD_SCRIPT_VALUES_FILE);
        try {
            return file.isFile() ? read(Files.readString(file.toPath(), StandardCharsets.UTF_8)) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** The file's text: a header, then each non-empty set as a [section] of sorted lines. */
    public String write() {
        Map<String, Set<String>> s = new TreeMap<>();
        layered(s, "restriction", params.restrictions());
        layered(s, "defined", params.defined());
        params.definedKinds().forEach((param, kinds) -> kinds.forEach(k -> put(s, "defined-kind." + k, param)));
        params.comparedValues().forEach((param, values) -> values.forEach(v -> put(s, "compared." + param, v)));
        words.properties().forEach((kind, byHow) -> byHow.forEach((how, ws) -> ws.forEach(w -> put(s, "property." + kind + "." + how, w))));
        words.heads().forEach((kind, ws) -> ws.forEach(w -> put(s, "head." + kind, w)));
        words.defined().forEach(w -> put(s, "defined-word", w));
        words.definedPrefixes().forEach(w -> put(s, "defined-prefix", w));
        words.definedSuffixes().forEach(w -> put(s, "defined-suffix", w));
        words.comparisonPrefixes().forEach(w -> put(s, "comparison-prefix", w));
        words.comparators().forEach(w -> put(s, "comparator", w));
        words.argumentKinds().forEach((prefix, kind) -> put(s, "argument." + kind, prefix));
        words.argumentWords().forEach((prefix, ws) -> ws.forEach(w -> put(s, "argument-word." + prefix, w)));
        StringBuilder sb = new StringBuilder("# Valid card-script param values, generated from the engine by the card-script tests.\n"
            + "# Regenerate with -DupdateValues=true; see docs/Development/Card-Script-Linting.md.\n");
        s.forEach((section, lines) -> {
            sb.append('\n').append('[').append(section).append("]\n");
            lines.forEach(l -> sb.append(quote(l)).append('\n'));
        });
        return sb.toString();
    }

    /** The values in a file's text. */
    public static CardScriptValues read(String text) {
        Map<String, Set<String>> s = sections(text);
        Map<String, Set<String>> definedKinds = new TreeMap<>(), compared = new TreeMap<>(), argumentWords = new TreeMap<>();
        Map<String, Map<String, Set<String>>> properties = new TreeMap<>();
        Map<String, Set<String>> heads = new TreeMap<>();
        Map<String, String> argumentKinds = new TreeMap<>();
        s.forEach((section, lines) -> {
            String[] p = section.split("\\.", 3);
            switch (p[0]) {
                case "defined-kind" -> lines.forEach(l -> definedKinds.computeIfAbsent(l, k -> new TreeSet<>()).add(p[1]));
                case "compared" -> compared.put(section.substring("compared.".length()), lines);
                case "property" -> properties.computeIfAbsent(p[1], k -> new TreeMap<>()).put(p[2], lines);
                case "head" -> heads.put(p[1], lines);
                case "argument" -> lines.forEach(l -> argumentKinds.put(l, p[1]));
                case "argument-word" -> argumentWords.put(section.substring("argument-word.".length()), lines);
                default -> { }
            }
        });
        CardScriptParams.RestrictionParams params = new CardScriptParams.RestrictionParams(layered(s, "restriction"),
            layered(s, "defined"), definedKinds, compared);
        CardScriptParams.RestrictionWords words = new CardScriptParams.RestrictionWords(properties, heads,
            get(s, "defined-word"), get(s, "defined-prefix"), get(s, "defined-suffix"), get(s, "comparison-prefix"),
            get(s, "comparator"), argumentKinds, argumentWords);
        return new CardScriptValues(params, words);
    }

    /** Each [section] of a file's text, with its lines. */
    static Map<String, Set<String>> sections(String text) {
        Map<String, Set<String>> out = new TreeMap<>();
        Set<String> current = null;
        for (String line : text.split("\r?\n")) {
            if (line.startsWith("#") || line.isEmpty()) {
                continue;
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                current = out.computeIfAbsent(line.substring(1, line.length() - 1), k -> new TreeSet<>());
            } else if (current != null) {
                current.add(unquote(line));
            }
        }
        return out;
    }

    private static void layered(Map<String, Set<String>> s, String name, CardScriptParams.Layered l) {
        l.shared().forEach(p -> put(s, name + ".shared", p));
        l.apis().forEach((api, ps) -> ps.forEach(p -> put(s, name + ".api." + api.name(), p)));
        l.trigger().forEach(p -> put(s, name + ".trigger", p));
        l.triggers().forEach((mode, ps) -> ps.forEach(p -> put(s, name + ".trigger." + mode.name(), p)));
        l.replacement().forEach(p -> put(s, name + ".replacement", p));
        l.replacements().forEach((event, ps) -> ps.forEach(p -> put(s, name + ".replacement." + event.name(), p)));
        l.statics().forEach(p -> put(s, name + ".static", p));
    }

    private static CardScriptParams.Layered layered(Map<String, Set<String>> s, String name) {
        return new CardScriptParams.Layered(get(s, name + ".shared"), byEnum(s, name + ".api.", ApiType.class, ApiType::valueOf),
            byEnum(s, name + ".trigger.", TriggerType.class, TriggerType::valueOf), byEnum(s, name + ".replacement.",
            ReplacementType.class, ReplacementType::valueOf), get(s, name + ".trigger"), get(s, name + ".replacement"),
            get(s, name + ".static"));
    }

    private static <E extends Enum<E>> Map<E, Set<String>> byEnum(Map<String, Set<String>> s, String prefix, Class<E> type,
            Function<String, E> valueOf) {
        Map<E, Set<String>> out = new EnumMap<>(type);
        s.forEach((section, lines) -> {
            if (section.startsWith(prefix)) {
                out.put(valueOf.apply(section.substring(prefix.length())), lines);
            }
        });
        return out;
    }

    private static Set<String> get(Map<String, Set<String>> s, String section) {
        return s.getOrDefault(section, new TreeSet<>());
    }

    private static void put(Map<String, Set<String>> s, String section, String line) {
        s.computeIfAbsent(section, k -> new TreeSet<>()).add(line);
    }

    /** A word an editor or the parser would change (spaces at either end, a leading [, # or ") is written in quotes. */
    private static String quote(String w) {
        return w.isEmpty() || !w.equals(w.trim()) || w.startsWith("[") || w.startsWith("#") || w.startsWith("\"") ? "\"" + w + "\"" : w;
    }

    private static String unquote(String line) {
        return line.length() >= 2 && line.startsWith("\"") && line.endsWith("\"") ? line.substring(1, line.length() - 1) : line;
    }
}

package forge.screens.workshop;

import java.util.Map;

import forge.gui.card.CardScriptLinter.Finding;

/**
 * Linter findings as sentences for the Workshop's Problems panel. Code spans are marked with backticks,
 * as the linter writes them. The wording follows the codes table in docs/Development/Card-Script-Linting.md.
 */
public final class LintText {

    private static final Map<String, String> HINTS = Map.ofEntries(
        Map.entry("KEY-TYPO", "The engine ignores parameters it doesn't know."),
        Map.entry("KEY-CASE", "Parameters are case-sensitive."),
        Map.entry("UNKNOWN-KEY", "Check the spelling, or remove it."),
        Map.entry("WRONG-KEY", "Remove it, or move it to the line that uses it."),
        Map.entry("INTERNAL-KEY", "Remove it."),
        Map.entry("MISSING-KEY", "Add it to the line."),
        Map.entry("ORPHAN", "Remove it, or refer to it from the line that should use it."),
        Map.entry("DUP-PARAM", "Remove one of them."),
        Map.entry("COST", "Check the cost's spelling."),
        Map.entry("MANA", "Write each symbol separately, for example `1 R`, or `no cost`."),
        Map.entry("NO-MANACOST", "Every card that isn't a land needs one."),
        Map.entry("TYPE-UNKNOWN", "The engine accepts it, but choices of a creature type won't offer it."),
        Map.entry("LEX-DOLLAR", "Write it as a parameter, for example `NumDmg$ 3`."),
        Map.entry("TRIG-CTX", "Move it to the trigger's SVar."),
        Map.entry("LOYALTY", "Add it to the line."),
        Map.entry("API-UNKNOWN", "Check the spelling."),
        Map.entry("DESC-COST", "Remove the cost from the description."),
        Map.entry("NO-NAME", "Add `Name:` and the card's name as the first line."),
        Map.entry("NAME-TAKEN", "Choose another name; Save refuses one already in use."),
        Map.entry("ORACLE-BREAK", "Join it to the Oracle line, writing the line break as `\\n`."),
        Map.entry("TYPE-EMPTY", "Write the card's types, for example `Creature Human`.")
    );

    private LintText() { }

    public static String sentence(final Finding f) {
        final String t = f.token();
        final String r = f.replacement();
        final String m = f.message();
        switch (f.code()) {
            case "KEY-TYPO":
                return "`" + t + "$` isn't a parameter. Did you mean `" + r + "$`?";
            case "KEY-CASE":
                return "`" + t + "$` has the wrong case. Did you mean `" + r + "$`?";
            case "UNKNOWN-KEY":
                return "`" + t + "$` isn't a parameter the engine reads.";
            case "WRONG-KEY":
                return "`" + t + "$` isn't used by " + after(m, "not used by ") + ".";
            case "INTERNAL-KEY":
                return "`" + t + "$` is set by the engine, not by scripts.";
            case "MISSING-KEY":
                return m + ".";
            case "ORPHAN":
                return "Nothing uses the SVar `" + t + "`.";
            case "REF-UNDEF":
                if (!m.endsWith("no such SVar on this face")) {
                    return "`" + t + "` isn't a room on this card's `K:Dungeon:` line.";
                }
                return m.substring(0, m.indexOf(" → ")) + " names an SVar `" + t + "`, but this card has none."
                    + (r != null ? " Did you mean `" + r + "`?" : "");
            case "DUP-PARAM":
                return m.contains("the engine keeps")
                    ? "`" + t + "$` appears twice on this line with different values. The engine uses the last one."
                    : "`" + t + "$` appears twice on this line.";
            case "COST":
                return m.endsWith("doesn't parse")
                    ? "The cost `" + t + "` doesn't parse."
                    : "`" + t + "` isn't a cost the engine knows, so it's treated as free.";
            case "MANA":
                if (t == null) {
                    return "The mana cost is empty.";
                }
                return r != null ? "Mana is written without braces. Did you mean `" + r + "`?" : "`" + t + "` isn't a mana symbol.";
            case "NO-NAME":
                return "This card has no `Name` line.";
            case "NAME-TAKEN":
                return "A card named `" + t + "` already exists.";
            case "ORACLE-BREAK":
                return "This line continues the Oracle text above it.";
            case "TYPE-EMPTY":
                return "The type line is empty.";
            case "TYPE-DASH":
                return "A script's type line has no dash. Did you mean `" + r + "`?";
            case "NO-MANACOST":
                return "This card has no `ManaCost` line.";
            case "TYPE-TYPO":
                return "`" + t + "` isn't a type. Did you mean `" + r + "`?";
            case "TYPE-UNKNOWN":
                return "`" + t + "` isn't in the type lists.";
            case "LEX-PREFIX":
                return r != null
                    ? "`" + (t.endsWith(":") ? t : t + ":") + "` isn't a line prefix. Did you mean `" + suggestion(f) + "`?"
                    : "`" + t + ":` isn't a line the card reader knows.";
            case "LEX-CURLY":
                return "This line has a curly apostrophe. Did you mean `'`?";
            case "LEX-PIPE":
                return "Put a space on each side of `|`.";
            case "LEX-DBLSPACE":
                return "There are two spaces after a `$`.";
            case "LEX-NOSPACE":
                return "Put a space after `" + t + "$`.";
            case "LEX-DOLLAR":
                if (m.contains("no param name")) {
                    return "`" + t + "` has a `$` with no parameter name before it.";
                }
                return m.contains("nothing reads it")
                    ? "`" + t + "` has no `$`, so nothing reads it."
                    : "`" + t + "` has no `$`, so it's set with an empty value.";
            case "CASE":
                return "`" + t + "` has the wrong case. Did you mean `" + r + "`?";
            case "TRIG-CTX":
                return "This `A:` line refers to a trigger, but an activated ability has none.";
            case "LOYALTY":
                return "A loyalty ability needs `Planeswalker$ True`.";
            case "API-UNKNOWN":
                if (t == null) {
                    return "This ability has no `AB$`, `SP$` or `DB$`.";
                }
                return r != null ? "`" + t + "` isn't a known name here. Did you mean `" + r + "`?"
                    : "`" + t + "` isn't a known API, trigger mode or replacement event.";
            case "DESC-COST":
                return "`SpellDescription$` repeats the activation cost.";
            default:
                return capitalize(m.replace(" → ", ": ")) + ".";
        }
    }

    public static String hint(final Finding f) {
        if ("REF-UNDEF".equals(f.code())) {
            return f.message().endsWith("no such SVar on this face") ? "Fix the name, or add the SVar to this face." : "Fix the room name.";
        }
        return HINTS.getOrDefault(f.code(), "");
    }

    /** The suggestion as the sentence shows it, which is also what the fix writes; null if there is none. */
    public static String suggestion(final Finding f) {
        if (f.replacement() == null) {
            return null;
        }
        if (f.code().startsWith("KEY-")) {
            return f.replacement() + "$";
        }
        return "LEX-PREFIX".equals(f.code()) && !f.replacement().endsWith(":") ? f.replacement() + ":" : f.replacement();
    }

    /** The text on the line that the fix replaces with {@link #suggestion}. */
    public static String target(final Finding f) {
        if (f.code().startsWith("KEY-")) {
            return f.token() + "$";
        }
        return "LEX-PREFIX".equals(f.code()) && !f.token().endsWith(":") ? f.token() + ":" : f.token();
    }

    private static String after(final String message, final String marker) {
        final int at = message.indexOf(marker);
        return at < 0 ? message : message.substring(at + marker.length());
    }

    private static String capitalize(final String s) {
        if (s.isEmpty() || s.charAt(0) == '`') {
            return s;
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}

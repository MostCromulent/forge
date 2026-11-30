package forge.gui.card;

import java.util.ArrayList;
import java.util.List;

/**
 * Where each {@link CardScriptLinter} finding sits in a card script, for the Card Workshop's highlighting:
 * the offending token where the linter names one, else the whole line.
 */
public final class CardScriptParser {

    public record Region(int offset, int length, CardScriptLinter.Finding finding) { }

    private CardScriptParser() { }

    public static List<Region> regions(final String script, final List<CardScriptLinter.Finding> findings) {
        // the text pane holds \n line ends, so offsets count one char per line break
        final String[] lines = script.split("\r?\n", -1);
        final int[] starts = new int[lines.length];
        for (int i = 1; i < lines.length; i++) {
            starts[i] = starts[i - 1] + lines[i - 1].length() + 1;
        }
        final List<Region> result = new ArrayList<>();
        for (final CardScriptLinter.Finding f : findings) {
            if (f.line() < 1 || f.line() > lines.length) {
                continue;
            }
            final String line = lines[f.line() - 1];
            // a param finding names the key: find "Key$" before falling back to the bare token
            int at = f.token() == null ? -1 : line.indexOf(f.token() + "$");
            if (at < 0 && f.token() != null) {
                at = line.indexOf(f.token());
            }
            if (at >= 0) {
                result.add(new Region(starts[f.line() - 1] + at, f.token().length(), f));
            } else {
                result.add(new Region(starts[f.line() - 1], line.length(), f));
            }
        }
        return result;
    }
}

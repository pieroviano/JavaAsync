package javaasync.eclipse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure helpers for navigation between {@code .jasync} sources and their generated Java, as {@code navigationMapping.ts}
 * and {@code generated.ts} of the VS Code extension. The source map is line based, so a column is found by looking for
 * the same identifier on the mapped line.
 */
public final class NavigationMapping {

    /** The first lines of a generated Java file: {@code // @javaasync-generated source=Name.jasync}. */
    static final Pattern GENERATED_MARKER = Pattern.compile("^\\s*//\\s*@javaasync-generated\\s+source=(\\S+)");
    /** How many lines at the top of a file are searched for the marker. */
    public static final int MARKER_LINES = 5;

    private static final Pattern IDENT = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

    private NavigationMapping() {
    }

    /** An identifier, which occurrence of it on its line this is (0 = the first), and where it is. */
    public record WordAt(String word, int occurrence, int start, int end) {
    }

    /** A column range of a line. */
    public record Columns(int start, int end) {
    }

    /** The source name of the marker in the first lines of a generated file, or null when it is not generated. */
    public static String generatedSourceName(List<String> firstLines) {
        for (int i = 0; i < Math.min(MARKER_LINES, firstLines.size()); i++) {
            Matcher m = GENERATED_MARKER.matcher(firstLines.get(i));
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    /** The identifier at (or touching) {@code column} of {@code line}, or null. */
    public static WordAt wordAt(String line, int column) {
        Map<String, Integer> seen = new HashMap<>();
        Matcher m = IDENT.matcher(line);
        while (m.find()) {
            int occurrence = seen.getOrDefault(m.group(), 0);
            if (column >= m.start() && column <= m.end()) {
                return new WordAt(m.group(), occurrence, m.start(), m.end());
            }
            seen.put(m.group(), occurrence + 1);
        }
        return null;
    }

    /**
     * The columns of {@code word} on {@code line} that correspond to the {@code occurrence}-th one on another line: the
     * same occurrence if it exists, otherwise the first one. Null when the word is not on the line.
     */
    public static Columns findWord(String line, String word, int occurrence) {
        int count = 0;
        Columns first = null;
        Matcher m = IDENT.matcher(line);
        while (m.find()) {
            if (!m.group().equals(word)) {
                continue;
            }
            Columns found = new Columns(m.start(), m.end());
            if (count == occurrence) {
                return found;
            }
            if (first == null) {
                first = found;
            }
            count++;
        }
        return first;
    }

    /**
     * Should a generated Java file that was just opened be replaced by its source? The line is the cursor's when the
     * editor opened; 0 is the marker comment, where nothing is ever navigated to, so a file that is opened plain stays.
     */
    public static boolean shouldRedirect(boolean enabled, boolean isGenerated, int selectionLine, boolean suppressed) {
        return enabled && isGenerated && !suppressed && selectionLine > 0;
    }
}

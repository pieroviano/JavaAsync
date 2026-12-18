package javaasync.lsp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeKind;

/**
 * Folding ranges from the text alone, so that they work while the code has errors: blocks in braces, block
 * comments and runs of imports.
 */
final class Folding {

    private Folding() {
    }

    static List<FoldingRange> compute(String text) {
        LineIndex index = new LineIndex(text);
        List<FoldingRange> ranges = new ArrayList<>();
        Deque<Integer> open = new ArrayDeque<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (text.startsWith("//", i)) {
                int eol = text.indexOf('\n', i);
                i = eol < 0 ? n : eol;
            } else if (text.startsWith("/*", i)) {
                int close = text.indexOf("*/", i + 2);
                int end = close < 0 ? n : close + 2;
                int startLine = index.position(i).getLine();
                int endLine = index.position(end).getLine();
                if (endLine > startLine) {
                    FoldingRange r = new FoldingRange(startLine, endLine);
                    r.setKind(FoldingRangeKind.Comment);
                    ranges.add(r);
                }
                i = end;
            } else if (text.startsWith("\"\"\"", i)) {
                int close = text.indexOf("\"\"\"", i + 3);
                i = close < 0 ? n : close + 3;
            } else if (c == '"' || c == '\'') {
                i++;
                while (i < n && text.charAt(i) != c && text.charAt(i) != '\n') {
                    i += text.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
            } else if (c == '{') {
                open.push(i);
                i++;
            } else if (c == '}') {
                if (!open.isEmpty()) {
                    int start = open.pop();
                    int startLine = index.position(start).getLine();
                    int closeLine = index.position(i).getLine();
                    // Keep the line with the closing brace visible when it only holds the brace.
                    int endLine = onlyBraceOnLine(text, i) ? closeLine - 1 : closeLine;
                    if (endLine > startLine) {
                        ranges.add(new FoldingRange(startLine, endLine));
                    }
                }
                i++;
            } else {
                i++;
            }
        }
        importRuns(text, ranges);
        return ranges;
    }

    private static boolean onlyBraceOnLine(String text, int brace) {
        for (int i = brace - 1; i >= 0 && text.charAt(i) != '\n'; i--) {
            if (!Character.isWhitespace(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static void importRuns(String text, List<FoldingRange> ranges) {
        String[] lines = text.split("\r\n|\r|\n", -1);
        int first = -1;
        int last = -1;
        for (int l = 0; l <= lines.length; l++) {
            boolean isImport = l < lines.length && lines[l].stripLeading().startsWith("import ");
            if (isImport) {
                if (first < 0) {
                    first = l;
                }
                last = l;
            } else if (first >= 0 && !(l < lines.length && lines[l].isBlank())) {
                if (last > first) {
                    FoldingRange r = new FoldingRange(first, last);
                    r.setKind(FoldingRangeKind.Imports);
                    ranges.add(r);
                }
                first = -1;
            }
        }
    }
}

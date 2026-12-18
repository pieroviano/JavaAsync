package javaasync.lsp;

import java.util.ArrayList;
import java.util.List;
import org.eclipse.lsp4j.Position;

/** Converts character offsets to LSP positions (0-based line, UTF-16 character) for one text. */
final class LineIndex {

    private final int length;
    private final int[] starts;

    LineIndex(String text) {
        length = text.length();
        List<Integer> list = new ArrayList<>();
        list.add(0);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' && (i + 1 >= text.length() || text.charAt(i + 1) != '\n')) {
                list.add(i + 1);
            }
        }
        starts = list.stream().mapToInt(Integer::intValue).toArray();
    }

    Position position(int offset) {
        int o = Math.max(0, Math.min(offset, length));
        int lo = 0;
        int hi = starts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= o) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return new Position(lo, o - starts[lo]);
    }

    /** The offset of a 1-based line and column, clamped to the text; the column counts characters. */
    int offset(int line, int column) {
        int l = Math.max(0, Math.min(line - 1, starts.length - 1));
        return Math.min(length, starts[l] + Math.max(0, column - 1));
    }
}

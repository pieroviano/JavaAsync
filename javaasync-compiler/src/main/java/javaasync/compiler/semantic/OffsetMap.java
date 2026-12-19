package javaasync.compiler.semantic;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Edits applied to an original text, producing a derived text, with offset mapping in both directions.
 * Edits are replacements of original ranges (an insertion is an empty range). Edits at the same original offset
 * are applied in the order they were added; edits must not overlap.
 */
final class OffsetMap {

    private record Edit(int start, int end, String text, int order) {
        int delta() {
            return text.length() - (end - start);
        }
    }

    private final String original;
    private final List<Edit> edits = new ArrayList<>();

    OffsetMap(String original) {
        this.original = original;
    }

    void insert(int offset, String text) {
        replace(offset, offset, text);
    }

    void replace(int start, int end, String text) {
        edits.add(new Edit(start, end, text, edits.size()));
    }

    /** The derived text. Freezes the edit order. */
    String apply() {
        edits.sort(Comparator.comparingInt(Edit::start).thenComparingInt(e -> e.end() - e.start())
                .thenComparingInt(Edit::order));
        StringBuilder sb = new StringBuilder(original.length() + 256);
        int pos = 0;
        for (Edit e : edits) {
            if (e.start() < pos) {
                throw new IllegalStateException("Overlapping edits at offset " + e.start());
            }
            sb.append(original, pos, e.start()).append(e.text());
            pos = e.end();
        }
        return sb.append(original, pos, original.length()).toString();
    }

    /** The original offset for a derived offset. Offsets inside inserted text map to the start of their edit. */
    int toOriginal(int derived) {
        int shift = 0;
        for (Edit e : edits) {
            int derivedStart = e.start() + shift;
            if (derived < derivedStart) {
                break;
            }
            if (derived < derivedStart + e.text().length()) {
                return e.start();
            }
            shift += e.delta();
        }
        return derived - shift;
    }

    /** Whether the derived offset is inside text that an edit put there, such as the type argument of a helper call. */
    boolean isGenerated(int derived) {
        int shift = 0;
        for (Edit e : edits) {
            int derivedStart = e.start() + shift;
            if (derived < derivedStart) {
                return false;
            }
            if (derived < derivedStart + e.text().length()) {
                return true;
            }
            shift += e.delta();
        }
        return false;
    }

    /** The derived offset of the original character at {@code original}, which must not be inside a replaced range. */
    int toDerived(int originalOffset) {
        int shift = 0;
        for (Edit e : edits) {
            if (e.end() <= originalOffset) {
                shift += e.delta();
            }
        }
        return originalOffset + shift;
    }
}

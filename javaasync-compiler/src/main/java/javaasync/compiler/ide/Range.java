package javaasync.compiler.ide;

/**
 * A range of a document, in character offsets of the text as the editor holds it: {@code start} inclusive,
 * {@code end} exclusive.
 */
public record Range(int start, int end) {

    public Range {
        if (start < 0 || end < start) {
            throw new IllegalArgumentException("Invalid range " + start + ".." + end);
        }
    }

    public int length() {
        return end - start;
    }

    public boolean contains(int offset) {
        return start <= offset && offset < end;
    }
}

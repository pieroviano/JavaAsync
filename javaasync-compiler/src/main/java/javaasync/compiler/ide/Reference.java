package javaasync.compiler.ide;

/** A use or the declaration of an element in a document. */
public record Reference(Range range, boolean declaration) {
}

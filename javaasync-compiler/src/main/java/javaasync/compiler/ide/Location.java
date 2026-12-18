package javaasync.compiler.ide;

/** A range in a document of the workspace. */
public record Location(String uri, Range range) {
}

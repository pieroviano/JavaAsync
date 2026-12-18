package javaasync.compiler.ide;

import java.util.Objects;

/**
 * The static type of an expression.
 *
 * @param type  the type, in Java syntax with qualified names; for an {@code await} expression the awaited result
 * @param range the expression in the document
 */
public record TypeInfo(String type, Range range) {

    public TypeInfo {
        Objects.requireNonNull(type);
        Objects.requireNonNull(range);
    }
}

package javaasync.compiler.ide;

/**
 * An {@code await} expression: the type of the awaited operand and of the result.
 *
 * @param range       the {@code await} keyword
 * @param operandType e.g. {@code java.util.concurrent.CompletableFuture<java.lang.String>}
 * @param resultType  e.g. {@code java.lang.String}
 */
public record AwaitInfo(Range range, String operandType, String resultType) {
}

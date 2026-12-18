package javaasync.compiler.ide;

import java.util.Optional;

/**
 * The method that contains a position, for editing its signature.
 *
 * @param name           the method name
 * @param declaration    the whole declaration, including the {@code async} modifier if there is one
 * @param returnType     the return type as written; empty for a constructor
 * @param async          whether the method is declared {@code async}
 * @param modifiersStart where a new modifier can be inserted
 * @param bodyAsync      whether the position is in the body of an async method (where {@code await} is legal)
 */
public record MethodInfo(String name, Range declaration, Optional<Range> returnType, boolean async,
                         int modifiersStart, boolean bodyAsync) {
}

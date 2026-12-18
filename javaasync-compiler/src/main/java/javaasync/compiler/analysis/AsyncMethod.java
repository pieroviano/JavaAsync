package javaasync.compiler.analysis;

import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;

/**
 * A validated {@code async} method.
 *
 * @param declaration the member declaration, including modifiers
 * @param name        the method name token
 * @param resultType  the {@code T} of {@code CompletableFuture<T>}, as written in the source
 * @param voidResult  whether {@code T} is {@code Void}
 * @param body        the method body
 */
public record AsyncMethod(ParserRuleContext declaration, Token name, String resultType, boolean voidResult,
                          JavaAsyncParser.MethodBodyContext body) {
}

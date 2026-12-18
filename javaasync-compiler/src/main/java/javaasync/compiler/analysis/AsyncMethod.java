package javaasync.compiler.analysis;

import java.util.List;
import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;

/**
 * A validated {@code async} method.
 *
 * @param declaration    the member declaration, including modifiers
 * @param asyncModifiers the {@code async} modifier tokens (more than one only in an invalid declaration)
 * @param name           the method name token
 * @param parameters     the formal parameters
 * @param resultType     the {@code T} of {@code CompletableFuture<T>}, as written in the source
 * @param voidResult     whether {@code T} is {@code Void}
 * @param body           the method body
 * @param returns        the {@code return} statements of this method, excluding those of lambdas and nested classes
 * @param awaits         the {@code await} expressions of this method, in source order
 */
public record AsyncMethod(ParserRuleContext declaration, List<Token> asyncModifiers, Token name,
                          JavaAsyncParser.FormalParametersContext parameters, String resultType, boolean voidResult,
                          JavaAsyncParser.MethodBodyContext body, List<JavaAsyncParser.StatementContext> returns,
                          List<JavaAsyncParser.AwaitExpressionContext> awaits) {

    public AsyncMethod {
        asyncModifiers = List.copyOf(asyncModifiers);
        returns = List.copyOf(returns);
        awaits = List.copyOf(awaits);
    }

    /** The statements directly in the method body. */
    public List<JavaAsyncParser.BlockStatementContext> statements() {
        return body.block().blockStatement();
    }
}

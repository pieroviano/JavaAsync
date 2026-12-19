package javaasync.compiler.analysis;

import java.util.List;
import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * A validated async body: an {@code async} method, or an {@code async} lambda.
 *
 * @param declaration    the member declaration, including modifiers; for a lambda, the lambda expression
 * @param asyncModifiers the {@code async} modifier tokens (more than one only in an invalid declaration); for a
 *                       lambda, its {@code async} token
 * @param name           the method name token; for a lambda, its {@code async} token
 * @param parameters     the formal parameters (a {@code FormalParametersContext}); for a lambda, its
 *                       {@code LambdaParametersContext}
 * @param resultType     the {@code T} of {@code CompletableFuture<T>}, as written in the source; null for a lambda,
 *                       whose {@code T} javac infers
 * @param voidResult     whether {@code T} is {@code Void}; for a lambda, whether it has no return with a value
 * @param body           the method body ({@code MethodBodyContext}), or the {@code LambdaBodyContext}
 * @param returns        the {@code return} statements of this body, excluding those of lambdas and nested classes
 * @param awaits         the {@code await} expressions of this body, in source order
 * @param cancellable    whether the method was declared {@code async(cancellable)}
 * @param awaitLoops     the {@code for (await T x : source)} loops of this body, in source order
 * @param stream         whether the method returns {@code Flow.Publisher<T>}: then {@code resultType} is the item type
 *                       {@code T}, {@code voidResult} is true, and the body emits items with {@code yield return}
 * @param yieldReturns   the {@code yield return} statements of this body, in source order
 */
public record AsyncMethod(ParserRuleContext declaration, List<Token> asyncModifiers, Token name,
                          ParserRuleContext parameters, String resultType, boolean voidResult,
                          ParserRuleContext body, List<JavaAsyncParser.StatementContext> returns,
                          List<JavaAsyncParser.AwaitExpressionContext> awaits, boolean cancellable,
                          List<JavaAsyncParser.EnhancedForControlContext> awaitLoops, boolean stream,
                          List<JavaAsyncParser.YieldReturnContext> yieldReturns) {

    public AsyncMethod {
        asyncModifiers = List.copyOf(asyncModifiers);
        returns = List.copyOf(returns);
        awaits = List.copyOf(awaits);
        awaitLoops = List.copyOf(awaitLoops);
        yieldReturns = List.copyOf(yieldReturns);
    }

    /**
     * The last token that the modifier {@code async} takes up: the {@code )} of {@code async(cancellable)}, or the
     * {@code async} token itself.
     */
    public Token modifierStop(Token async) {
        JavaAsyncParser.AsyncOptionContext option = optionOf(declaration, async);
        return option == null ? async : option.getStop();
    }

    /** The parenthesized option written right after the {@code async} token, or null. */
    public static JavaAsyncParser.AsyncOptionContext optionOf(ParseTree node, Token async) {
        if (node instanceof JavaAsyncParser.BlockContext || node instanceof JavaAsyncParser.MethodBodyContext
                || node instanceof JavaAsyncParser.LambdaBodyContext) {
            return null;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            ParseTree child = node.getChild(i);
            if (child instanceof TerminalNode t && t.getSymbol() == async) {
                return i + 1 < node.getChildCount() && node.getChild(i + 1) instanceof JavaAsyncParser.AsyncOptionContext o
                        ? o : null;
            }
            JavaAsyncParser.AsyncOptionContext found = child instanceof TerminalNode ? null : optionOf(child, async);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    public boolean isLambda() {
        return declaration instanceof JavaAsyncParser.LambdaExpressionContext;
    }

    /** The block of the body, or null: a lambda with an expression for a body, or a method without a body. */
    public JavaAsyncParser.BlockContext block() {
        if (body instanceof JavaAsyncParser.MethodBodyContext m) {
            return m.block();
        }
        return body instanceof JavaAsyncParser.LambdaBodyContext l ? l.block() : null;
    }

    /** The expression of a lambda whose body is an expression, or null. */
    public JavaAsyncParser.ExpressionContext expressionBody() {
        return body instanceof JavaAsyncParser.LambdaBodyContext l ? l.expression() : null;
    }

    /** Whether there is a body to transform: a block, or the expression of a lambda. */
    public boolean hasBody() {
        return body != null && (block() != null || expressionBody() != null);
    }

    public Token bodyStart() {
        return body.getStart();
    }

    public Token bodyStop() {
        return body.getStop();
    }

    /** The statements directly in the body; none for the expression of a lambda. */
    public List<JavaAsyncParser.BlockStatementContext> statements() {
        JavaAsyncParser.BlockContext block = block();
        return block == null ? List.of() : block.blockStatement();
    }
}

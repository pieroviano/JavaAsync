package javaasync.compiler.analysis;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.SourceFile;
import javaasync.grammar.JavaAsyncParser;
import javaasync.grammar.JavaAsyncParser.AwaitExpressionContext;
import javaasync.grammar.JavaAsyncParser.BlockStatementContext;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * Restrictions of the current (straight-line) transformation. An {@code await} must:
 * <ul>
 *   <li>be in a statement directly in the method body: a local variable declaration, an expression statement,
 *       {@code return} or {@code throw}, and not nested in another statement;</li>
 *   <li>be the only {@code await} of that statement;</li>
 *   <li>be the first thing the statement evaluates, so that evaluating it ahead of the rest of the statement
 *       preserves Java's left-to-right evaluation order. Only literals, {@code this}, type names and the target
 *       variable of a simple assignment may precede it, and it may not be in a conditionally evaluated operand.</li>
 * </ul>
 * Local class declarations directly in an async method body are also rejected for now.
 */
public final class AwaitPlacement {

    private AwaitPlacement() {
    }

    public static List<Diagnostic> check(SourceFile source, AsyncMethod method) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (BlockStatementContext s : method.statements()) {
            if (s.localTypeDeclaration() != null) {
                diagnostics.add(error(source, DiagnosticCode.LOCAL_TYPE_IN_ASYNC, s.getStart(),
                        "local type declarations in async methods are not supported yet"));
            }
        }
        Map<BlockStatementContext, Integer> awaitsPerStatement = new IdentityHashMap<>();
        for (AwaitExpressionContext await : method.awaits()) {
            Token at = await.AWAIT().getSymbol();
            BlockStatementContext top = topLevelStatement(method, await);
            String nested = nestedIn(await, top);
            if (nested != null) {
                diagnostics.add(error(source, DiagnosticCode.AWAIT_IN_NESTED_STATEMENT, at,
                        "'await' " + nested + " is not supported yet; use it in a statement directly in the"
                                + " method body"));
            } else if (awaitsPerStatement.merge(top, 1, Integer::sum) > 1) {
                diagnostics.add(error(source, DiagnosticCode.AWAIT_MULTIPLE_IN_STATEMENT, at,
                        "only one 'await' per statement is supported yet; split the statement"));
            } else if (!isEvaluatedFirst(await, top)) {
                diagnostics.add(error(source, DiagnosticCode.AWAIT_NOT_EVALUATED_FIRST, at,
                        "'await' must be the first operation of its statement for now (other operands are"
                                + " evaluated before it, or conditionally); assign its result to a local first"));
            }
        }
        return diagnostics;
    }

    /** The statement directly in the method body that contains {@code await}. */
    static BlockStatementContext topLevelStatement(AsyncMethod method, ParserRuleContext await) {
        ParserRuleContext body = method.body().block();
        ParserRuleContext c = await;
        while (c.getParent() != body) {
            c = c.getParent();
        }
        return (BlockStatementContext) c;
    }

    /** Why the await is not directly in a supported top-level statement, or null if it is. */
    private static String nestedIn(AwaitExpressionContext await, BlockStatementContext top) {
        JavaAsyncParser.StatementContext statement = top.statement();
        if (statement != null && !isSupportedTopLevel(statement)) {
            if (statement.blockLabel != null) {
                return "inside a nested block";
            }
            if (statement.identifierLabel != null) {
                return "inside a labeled statement";
            }
            return "inside a '" + statement.getStart().getText() + "' statement";
        }
        for (ParserRuleContext c = await.getParent(); c != top && c != statement; c = c.getParent()) {
            if (c instanceof JavaAsyncParser.SwitchExpressionContext) {
                return "inside a switch expression";
            }
            if (c instanceof JavaAsyncParser.StatementContext || c instanceof JavaAsyncParser.BlockContext) {
                return "inside a nested block";
            }
        }
        return null;
    }

    private static boolean isSupportedTopLevel(JavaAsyncParser.StatementContext s) {
        return s.statementExpression != null || s.RETURN() != null || s.THROW() != null;
    }

    private static boolean isEvaluatedFirst(AwaitExpressionContext await, BlockStatementContext top) {
        ParseTree child = await;
        for (ParserRuleContext p = await.getParent(); p != top; child = p, p = p.getParent()) {
            if (isConditionalOperand(p, child)) {
                return false;
            }
            for (int i = 0; p.getChild(i) != child; i++) {
                if (!isEvaluatedBeforeHarmlessly(p, p.getChild(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isConditionalOperand(ParserRuleContext p, ParseTree child) {
        if (p instanceof JavaAsyncParser.BinaryOperatorExpressionContext b && b.bop != null
                && (b.bop.getText().equals("&&") || b.bop.getText().equals("||"))) {
            return child == b.expression(1);
        }
        return p instanceof JavaAsyncParser.TernaryExpressionContext t && child != t.expression(0);
    }

    /** Whether {@code sibling}, evaluated before the await in parent {@code p}, may be evaluated after it instead. */
    private static boolean isEvaluatedBeforeHarmlessly(ParserRuleContext p, ParseTree sibling) {
        if (p instanceof JavaAsyncParser.BinaryOperatorExpressionContext b && b.bop != null
                && b.bop.getText().equals("=") && sibling == b.expression(0)) {
            return isSimpleVariable(b.expression(0));
        }
        if (sibling instanceof JavaAsyncParser.IdentifierContext
                && (p instanceof JavaAsyncParser.LocalVariableDeclarationContext
                        || p instanceof JavaAsyncParser.MethodCallContext)) {
            return true; // a declared name or a method name, not a variable read
        }
        return hasNoEffect(sibling);
    }

    /** A local variable or field named without a qualifier other than {@code this}. */
    private static boolean isSimpleVariable(JavaAsyncParser.ExpressionContext e) {
        if (e instanceof JavaAsyncParser.PrimaryExpressionContext pe) {
            return pe.primary().identifier() != null;
        }
        return e instanceof JavaAsyncParser.MemberReferenceExpressionContext m
                && m.identifier() != null
                && m.expression() instanceof JavaAsyncParser.PrimaryExpressionContext pe
                && pe.primary().THIS() != null;
    }

    /** Evaluating {@code tree} has no effect and reads no variable. */
    private static boolean hasNoEffect(ParseTree tree) {
        if (tree instanceof TerminalNode
                || tree instanceof JavaAsyncParser.LiteralContext
                || tree instanceof JavaAsyncParser.TypeTypeContext
                || tree instanceof JavaAsyncParser.TypeTypeOrVoidContext
                || tree instanceof JavaAsyncParser.TypeArgumentsContext
                || tree instanceof JavaAsyncParser.NonWildcardTypeArgumentsContext
                || tree instanceof JavaAsyncParser.AnnotationContext
                || tree instanceof JavaAsyncParser.VariableModifierContext
                || tree instanceof JavaAsyncParser.VariableDeclaratorIdContext
                || tree instanceof JavaAsyncParser.CreatedNameContext) {
            return true;
        }
        if (tree instanceof JavaAsyncParser.IdentifierContext
                || tree instanceof JavaAsyncParser.MethodCallContext
                || tree instanceof JavaAsyncParser.ObjectCreationExpressionContext
                || tree instanceof JavaAsyncParser.LambdaExpressionContext
                || tree instanceof JavaAsyncParser.SwitchExpressionContext) {
            return false;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (!hasNoEffect(tree.getChild(i))) {
                return false;
            }
        }
        return true;
    }

    private static Diagnostic error(SourceFile source, DiagnosticCode code, Token at, String message) {
        return Diagnostic.error(code, source.name(), at.getLine(), at.getCharPositionInLine() + 1, message);
    }
}

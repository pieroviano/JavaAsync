package javaasync.compiler.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.compiler.semantic.SemanticModel;
import javaasync.grammar.JavaAsyncLexer;
import javaasync.grammar.JavaAsyncParser;
import javaasync.grammar.JavaAsyncParser.AwaitExpressionContext;
import javaasync.grammar.JavaAsyncParser.BlockStatementContext;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * Rewrites an async method with straight-line awaits into a state machine (language spec, sections 5 and 6):
 *
 * <ul>
 *   <li>a local class {@code $Frame} holds the state number, the parameters, the locals declared directly in the
 *       body and the result of each await, so they survive suspension;</li>
 *   <li>a {@code Runnable} step function runs the body from the current state, inside {@code for (;;) switch}.
 *       Each await registers a {@code whenComplete} callback. If the stage is already complete, the step continues
 *       in the same loop (constant stack depth); otherwise it returns and the callback runs the next step;</li>
 *   <li>{@code return e} completes the returned future; any exception completes it exceptionally.</li>
 * </ul>
 *
 * Lambdas keep the enclosing {@code this}, so the user's code runs unchanged apart from variable names.
 * Requires {@link javaasync.compiler.analysis.AwaitPlacement} to have accepted the method.
 */
public final class AsyncMethodTransformer {

    /** Rewriter program for statement text; the default program holds the edits to the file. */
    private static final String STATEMENTS = "javaasync.statements";
    private static final String INDENT = "    ";

    private final ParsedUnit unit;
    private final AsyncMethod method;
    private final SemanticModel model;
    private final TokenStreamRewriter rewriter;
    private final String nl;
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final List<String> fields = new ArrayList<>();
    private final List<String> awaitFields = new ArrayList<>();

    private AsyncMethodTransformer(ParsedUnit unit, AsyncMethod method, SemanticModel model,
                                   TokenStreamRewriter rewriter) {
        this.unit = unit;
        this.method = method;
        this.model = model;
        this.rewriter = rewriter;
        this.nl = unit.source().text().contains("\r\n") ? "\r\n" : "\n";
    }

    /** Records the edits for {@code method} in the default program of {@code rewriter}; returns any errors. */
    public static List<Diagnostic> transform(ParsedUnit unit, AsyncMethod method, SemanticModel model,
                                             TokenStreamRewriter rewriter) {
        AsyncMethodTransformer t = new AsyncMethodTransformer(unit, method, model, rewriter);
        String body = t.generate();
        if (t.diagnostics.isEmpty()) {
            for (Token async : method.asyncModifiers()) {
                rewriter.delete(async);
                Token next = unit.tokens().get(async.getTokenIndex() + 1);
                if (next.getType() == JavaAsyncLexer.WS) {
                    rewriter.delete(next);
                }
            }
            rewriter.replace(method.body().getStart(), method.body().getStop(), body);
        }
        return t.diagnostics;
    }

    private String generate() {
        rewriteStatementTokens();
        List<BlockStatementContext> statements = method.statements();
        List<AwaitExpressionContext> awaits = method.awaits();
        List<String> operands = new ArrayList<>();
        for (int k = 0; k < awaits.size(); k++) {
            AwaitExpressionContext await = awaits.get(k);
            operands.add(text(await.expression()));
            rewriter.replace(STATEMENTS, await.getStart(), await.getStop(), "$frame.$await" + k);
            Optional<String> type = model.awaitType(await.AWAIT().getSymbol());
            if (type.isEmpty()) {
                notDenotable(await.AWAIT().getSymbol(), "the result of this await");
            }
            awaitFields.add(type.orElse("?") + " $await" + k + ";");
        }

        String base = indentationOf(method.declaration().getStart());
        String i1 = base + INDENT;
        String i5 = i1 + INDENT.repeat(4);
        String i6 = i5 + INDENT;

        StringBuilder cases = new StringBuilder();
        int next = 0;
        for (int k = 0; k <= awaits.size(); k++) {
            cases.append(i5).append("case ").append(k).append(": {").append(nl);
            if (k > 0) {
                appendResume(cases, i6);
            }
            boolean last = k == awaits.size();
            int end = last ? statements.size() : statementIndexOf(awaits.get(k));
            StringBuilder segment = new StringBuilder();
            if (k > 0) {
                appendStatement(segment, statements.get(next - 1), last ? i6 + INDENT : i6, true);
            }
            for (; next < end; next++) {
                appendStatement(segment, statements.get(next), last ? i6 + INDENT : i6, false);
            }
            if (last) {
                if (!segment.isEmpty()) {
                    // 'if (true)' keeps the code after it reachable even when the segment ends with a return.
                    cases.append(i6).append("if (true) {").append(nl).append(segment)
                            .append(i6).append('}').append(nl);
                }
                if (method.voidResult()) {
                    cases.append(i6).append("$result.complete(null);").append(nl);
                }
                cases.append(i6).append("return;").append(nl);
            } else {
                cases.append(segment);
                BlockStatementContext awaitStatement = statements.get(end);
                appendLeadingComments(cases, awaitStatement, i6);
                appendSuspend(cases, i6, k, awaits.get(k), awaitStatement, operands.get(k));
                next = end + 1;
            }
            cases.append(i5).append('}').append(nl);
        }

        List<String> parameterNames = new ArrayList<>();
        List<String> parameterFields = new ArrayList<>();
        for (JavaAsyncParser.FormalParameterContext p : formalParameters()) {
            String name = p.variableDeclaratorId().identifier().getText();
            String type = text(p.typeType()) + (p.ELLIPSIS() != null ? "[]" : "") + dims(p.variableDeclaratorId());
            parameterFields.add(type + " " + name + ";");
            parameterNames.add(name);
        }

        String i2 = i1 + INDENT;
        String i3 = i2 + INDENT;
        String i4 = i3 + INDENT;
        StringBuilder b = new StringBuilder();
        b.append('{').append(nl);
        b.append(i1).append("// JavaAsync: state machine for async method '").append(method.name().getText())
                .append("'. Variables used across 'await' are fields of $Frame.").append(nl);
        b.append(i1).append("final class $Frame {").append(nl);
        b.append(i2).append("int $state;").append(nl);
        b.append(i2).append("java.lang.Runnable $step;").append(nl);
        b.append(i2).append("java.lang.Throwable $error;").append(nl);
        for (String f : parameterFields) {
            b.append(i2).append(f).append(nl);
        }
        for (String f : fields) {
            b.append(i2).append(f).append(nl);
        }
        for (String f : awaitFields) {
            b.append(i2).append(f).append(nl);
        }
        b.append(i1).append('}').append(nl);
        b.append(i1).append("final $Frame $frame = new $Frame();").append(nl);
        for (String p : parameterNames) {
            b.append(i1).append("$frame.").append(p).append(" = ").append(p).append(';').append(nl);
        }
        b.append(i1).append("final java.util.concurrent.CompletableFuture<").append(method.resultType())
                .append("> $result = new java.util.concurrent.CompletableFuture<>();").append(nl);
        b.append(i1).append("$frame.$step = () -> {").append(nl);
        b.append(i2).append("try {").append(nl);
        b.append(i3).append("for (;;) {").append(nl);
        b.append(i4).append("switch ($frame.$state) {").append(nl);
        b.append(cases);
        b.append(i5).append("default:").append(nl);
        b.append(i6).append("throw new java.lang.IllegalStateException(\"Invalid state \" + $frame.$state);")
                .append(nl);
        b.append(i4).append('}').append(nl);
        b.append(i3).append('}').append(nl);
        b.append(i2).append("} catch (java.lang.Throwable $t) {").append(nl);
        b.append(i3).append("$result.completeExceptionally($t);").append(nl);
        b.append(i2).append('}').append(nl);
        b.append(i1).append("};").append(nl);
        b.append(i1).append("$frame.$step.run();").append(nl);
        b.append(i1).append("return $result;").append(nl);
        b.append(base).append('}');
        return b.toString();
    }

    /** Variable references become frame fields; returns complete the result future. */
    private void rewriteStatementTokens() {
        for (Token t : unit.tokens().get(method.body().getStart().getTokenIndex(),
                method.body().getStop().getTokenIndex())) {
            if (model.isHoistedReference(t)) {
                rewriter.replace(STATEMENTS, t, t, "$frame." + t.getText());
            }
        }
        for (JavaAsyncParser.StatementContext r : method.returns()) {
            Token ret = r.RETURN().getSymbol();
            Token semi = r.getStop();
            if (r.expression().isEmpty()) {
                rewriter.replace(STATEMENTS, ret, ret, "{ $result.complete(null); return");
                rewriter.replace(STATEMENTS, semi, semi, "; }");
            } else {
                rewriter.replace(STATEMENTS, ret, ret, "{ $result.complete(");
                rewriter.replace(STATEMENTS, semi, semi, "); return; }");
                Token space = unit.tokens().get(ret.getTokenIndex() + 1);
                if (space.getType() == JavaAsyncLexer.WS) {
                    rewriter.delete(STATEMENTS, space, space);
                }
            }
        }
    }

    private void appendResume(StringBuilder sb, String indent) {
        String in = indent + INDENT;
        sb.append(indent).append("if ($frame.$error != null) {").append(nl);
        sb.append(in).append("java.lang.Throwable $error = $frame.$error;").append(nl);
        sb.append(in).append("if ($error instanceof java.util.concurrent.CompletionException")
                .append(" && $error.getCause() != null) {").append(nl);
        sb.append(in).append(INDENT).append("$error = $error.getCause();").append(nl);
        sb.append(in).append('}').append(nl);
        sb.append(in).append("throw $error;").append(nl);
        sb.append(indent).append('}').append(nl);
    }

    private void appendSuspend(StringBuilder sb, String indent, int k, AwaitExpressionContext await,
                               BlockStatementContext statement, String operand) {
        String in = indent + INDENT;
        String stage = isPostfixOrPrimary(await.expression()) ? operand : "(" + operand + ")";
        stage = reindent(stage, indentationOf(statement.getStart()), indent);
        sb.append(indent).append("// await, line ").append(await.getStart().getLine()).append(nl);
        sb.append(indent).append("java.util.concurrent.atomic.AtomicBoolean $gate")
                .append(" = new java.util.concurrent.atomic.AtomicBoolean();").append(nl);
        sb.append(indent).append("$frame.$state = ").append(k + 1).append(';').append(nl);
        sb.append(stage).append(".whenComplete(($v, $e) -> {").append(nl);
        sb.append(in).append("$frame.$await").append(k).append(" = $v;").append(nl);
        sb.append(in).append("$frame.$error = $e;").append(nl);
        sb.append(in).append("if (!$gate.compareAndSet(false, true)) {").append(nl);
        sb.append(in).append(INDENT).append("$frame.$step.run();").append(nl);
        sb.append(in).append('}').append(nl);
        sb.append(indent).append("});").append(nl);
        sb.append(indent).append("if (!$gate.compareAndSet(false, true)) {").append(nl);
        sb.append(in).append("continue; // already complete: run the next state now").append(nl);
        sb.append(indent).append('}').append(nl);
        sb.append(indent).append("return; // suspended: the callback runs the next state").append(nl);
    }

    /**
     * Appends a top-level statement, with its leading comments. For the statement of an await, {@code suffix}
     * selects the part after the await; locals declared directly in the body become field assignments.
     */
    private void appendStatement(StringBuilder sb, BlockStatementContext s, String indent, boolean suffix) {
        String original = indentationOf(s.getStart());
        if (!suffix) {
            appendLeadingComments(sb, s, indent);
        }
        if (s.localVariableDeclaration() != null) {
            for (String assignment : hoistDeclaration(s.localVariableDeclaration())) {
                sb.append(reindent(assignment, original, indent)).append(nl);
            }
            return;
        }
        JavaAsyncParser.StatementContext statement = s.statement();
        if (suffix && statement != null && statement.statementExpression instanceof AwaitExpressionContext) {
            return; // 'await e;' has nothing left to do after the await
        }
        sb.append(reindent(text(s), original, indent)).append(nl);
    }

    private void appendLeadingComments(StringBuilder sb, BlockStatementContext s, String indent) {
        List<Token> hidden = unit.tokens().getHiddenTokensToLeft(s.getStart().getTokenIndex());
        if (hidden == null) {
            return;
        }
        for (Token t : hidden) {
            if (t.getType() == JavaAsyncLexer.COMMENT || t.getType() == JavaAsyncLexer.LINE_COMMENT) {
                sb.append(reindent(t.getText(), indentationOf(s.getStart()), indent)).append(nl);
            }
        }
    }

    /** {@code T a = x, b;} becomes {@code $frame.a = x;}, and fields {@code T a; T b;}. */
    private List<String> hoistDeclaration(JavaAsyncParser.LocalVariableDeclarationContext d) {
        List<String> assignments = new ArrayList<>();
        if (d.VAR() != null) {
            String name = d.identifier().getText();
            Optional<String> type = model.variableType(method.body(), name);
            if (type.isEmpty()) {
                notDenotable(d.identifier().getStart(), "the type of '" + name + "'");
            }
            fields.add(type.orElse("?") + " " + name + ";");
            assignments.add("$frame." + name + " = " + text(d.expression()) + ";");
            return assignments;
        }
        String typeText = text(d.typeType());
        for (JavaAsyncParser.VariableDeclaratorContext v : d.variableDeclarators().variableDeclarator()) {
            String name = v.variableDeclaratorId().identifier().getText();
            String type = typeText + dims(v.variableDeclaratorId());
            fields.add(type + " " + name + ";");
            JavaAsyncParser.VariableInitializerContext init = v.variableInitializer();
            if (init != null) {
                String value = init.arrayInitializer() != null ? "new " + type + " " + text(init) : text(init);
                assignments.add("$frame." + name + " = " + value + ";");
            }
        }
        return assignments;
    }

    private List<JavaAsyncParser.FormalParameterContext> formalParameters() {
        List<JavaAsyncParser.FormalParameterContext> result = new ArrayList<>();
        collect(method.parameters(), result);
        return result;
    }

    private static void collect(ParseTree tree, List<JavaAsyncParser.FormalParameterContext> result) {
        if (tree instanceof JavaAsyncParser.FormalParameterContext p) {
            result.add(p);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collect(tree.getChild(i), result);
        }
    }

    private int statementIndexOf(AwaitExpressionContext await) {
        ParserRuleContext c = await;
        while (c.getParent() != method.body().block()) {
            c = c.getParent();
        }
        return method.statements().indexOf((BlockStatementContext) c);
    }

    private static boolean isPostfixOrPrimary(JavaAsyncParser.ExpressionContext e) {
        return e instanceof JavaAsyncParser.MethodCallExpressionContext
                || e instanceof JavaAsyncParser.MemberReferenceExpressionContext
                || e instanceof JavaAsyncParser.PrimaryExpressionContext;
    }

    private static String dims(JavaAsyncParser.VariableDeclaratorIdContext id) {
        return "[]".repeat(id.LBRACK().size());
    }

    /** The rewritten source text of {@code ctx}, including comments inside it. */
    private String text(ParserRuleContext ctx) {
        return rewriter.getText(STATEMENTS, Interval.of(ctx.getStart().getTokenIndex(), ctx.getStop().getTokenIndex()));
    }

    /** The whitespace before {@code t} on its line, or "" if something else precedes it. */
    private String indentationOf(Token t) {
        String text = unit.source().text();
        int start = t.getStartIndex();
        int lineStart = start;
        while (lineStart > 0 && text.charAt(lineStart - 1) != '\n' && text.charAt(lineStart - 1) != '\r') {
            lineStart--;
        }
        String prefix = text.substring(lineStart, start);
        return prefix.isBlank() ? prefix : "";
    }

    /** Re-indents a multi-line fragment from {@code from} to {@code to}, keeping relative indentation. */
    private String reindent(String fragment, String from, String to) {
        String[] lines = fragment.split("\r?\n", -1);
        StringBuilder sb = new StringBuilder(to).append(lines[0]);
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            sb.append(nl);
            if (!line.isBlank()) {
                sb.append(to).append(line.startsWith(from) ? line.substring(from.length()) : line.stripLeading());
            }
        }
        return sb.toString();
    }

    private void notDenotable(Token at, String what) {
        diagnostics.add(Diagnostic.error(DiagnosticCode.TYPE_NOT_DENOTABLE, unit.source().name(), at.getLine(),
                at.getCharPositionInLine() + 1, what + " has a type that cannot be written in Java source"
                        + " (e.g. an anonymous class); declare it with an explicit type"));
    }
}

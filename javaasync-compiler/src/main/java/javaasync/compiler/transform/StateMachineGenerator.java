package javaasync.compiler.transform;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.regex.Pattern;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.compiler.semantic.SemanticModel;
import javaasync.compiler.semantic.SemanticModel.Variable;
import javaasync.grammar.JavaAsyncLexer;
import javaasync.grammar.JavaAsyncParser;
import javaasync.grammar.JavaAsyncParser.AwaitExpressionContext;
import javaasync.grammar.JavaAsyncParser.BinaryOperatorExpressionContext;
import javaasync.grammar.JavaAsyncParser.BlockStatementContext;
import javaasync.grammar.JavaAsyncParser.ExpressionContext;
import javaasync.grammar.JavaAsyncParser.StatementContext;
import javax.lang.model.element.ElementKind;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * Rewrites an async method into a state machine (language spec, sections 5 to 8).
 *
 * <p>A local class {@code $Frame} holds the state number, the parameters, the locals of the lowered code and the
 * temporaries, so they survive suspension. A {@code Runnable} step function runs the body from the current state
 * inside {@code $machine: for (;;) try { switch (state) ... } catch (Throwable)}:
 * <ul>
 *   <li>a statement that contains no {@code await} is copied ({@code verbatim}); statements that do are lowered
 *       into states, with jumps {@code $frame.$state = N; continue $machine;};</li>
 *   <li>operands evaluated before an {@code await} are spilled into temporaries, preserving Java's left-to-right
 *       evaluation; {@code &&}, {@code ||} and {@code ?:} with an {@code await} become control flow;</li>
 *   <li>each await registers a {@code whenComplete} callback. If the stage is already complete the step continues in
 *       the same loop (constant stack depth); otherwise it returns and the callback runs the next step;</li>
 *   <li>every state belongs to a region; the catch clause sends an exception to the region's handler state: a
 *       catch dispatch, or the entry of a {@code finally} with a pending completion (0 normal, 1 throw, 2 jump);</li>
 *   <li>{@code return}, {@code break} and {@code continue} that leave a lowered {@code finally} run it first.</li>
 * </ul>
 * Lambdas keep the enclosing {@code this}; a lambda or anonymous class that uses a hoisted variable reads a copy
 * made where it is created, because a frame field is shared by all iterations of a loop.
 */
public final class StateMachineGenerator {

    private static final String INDENT = "    ";
    private static final String RETVAL = "$frame.$retval";
    /** Marks a line of a text block, to be emitted unchanged: a noncharacter, not expected at a line start. */
    private static final String VERBATIM_LINE = "\uFFFF";
    /** Around the source line that a line of the text of a nested lambda comes from; not expected in source. */
    private static final char LINE_OPEN = '\uFFFE';
    private static final char LINE_CLOSE = '\uFFFD';
    /** Around an assignment that a lambda of the same text captures: {@code OPEN id CLOSE ... END id CLOSE}. */
    private static final char COPY_OPEN = '\uFFFC';
    private static final char COPY_END = '\uFFFB';
    private static final char COPY_CLOSE = '\uFFFA';
    private static final Pattern COPY_MARK = Pattern.compile("([\uFFFC\uFFFB])(\uFFF9?)(\\d+)(p?)\uFFFA");
    /** Marks the copy marks that were made before the text was rendered: only the render of a lambda resolves them. */
    private static final char COPY_EARLY = '\uFFF9';
    private static final Pattern LINE_MARK = Pattern.compile("\uFFFE(\\d+)\uFFFD");
    private static final Set<String> ASSIGNMENT_OPERATORS =
            Set.of("=", "+=", "-=", "*=", "/=", "&=", "|=", "^=", ">>=", ">>>=", "<<=", "%=");
    private static final Map<String, String> UNBOXED = Map.of(
            "java.lang.Boolean", "boolean", "java.lang.Byte", "byte", "java.lang.Short", "short",
            "java.lang.Character", "char", "java.lang.Integer", "int", "java.lang.Long", "long",
            "java.lang.Float", "float", "java.lang.Double", "double");
    private static final Set<String> PRIMITIVES = Set.copyOf(UNBOXED.values());
    private static final Pattern SYNTHETIC = Pattern.compile("\\$frame\\.\\$[A-Za-z0-9]+");
    private static final Pattern SIMPLE = Pattern.compile("[A-Za-z0-9_$.]+");

    /** Replaces the tokens up to {@code stop}; {@code self}: also when rendering exactly that range. */
    private record Replacement(int stop, boolean self, Supplier<String> text) {
    }

    /** Exceptions in a state of a region go to {@code handler}, or complete the result if it is -1. */
    private record Region(int handler) {
    }

    private sealed interface Scope permits JumpScope, FinallyScope, YieldScope {
    }

    /** A statement that {@code break} or {@code continue} can target; -1 for no continue target. */
    private record JumpScope(ParserRuleContext target, int breakLabel, int continueLabel) implements Scope {
    }

    private record FinallyScope(int k, int entry) implements Scope {
    }

    /** A lowered switch expression: {@code yield} stores its value in {@code temp} and jumps to {@code end}. */
    private record YieldScope(ParserRuleContext target, String temp, int end) implements Scope {
    }

    /** A case of the state switch; more than one label when states without code were merged. */
    private static final class State {
        final List<Integer> ids = new ArrayList<>();
        int handler;
        int line = -1;
        final StringBuilder code = new StringBuilder();
        /** The source line of each line of {@code code}. */
        final List<Integer> sourceLines = new ArrayList<>();

        void addLine(String text, String nl, int sourceLine) {
            code.append(text).append(nl);
            sourceLines.add(sourceLine);
        }

        State(int id, int handler) {
            this.ids.add(id);
            this.handler = handler;
        }
    }

    private final ParsedUnit unit;
    private final AsyncMethod method;
    private final SemanticModel model;
    /** The generator of the async body that contains this async lambda, or null. */
    private final StateMachineGenerator parent;
    /** Every async body of the file, to find the lambdas inside this one. */
    private final List<AsyncMethod> allBodies;
    /** Numbers the lambdas generated inside other bodies, shared by the generators of one top-level body. */
    private final int[] lambdaCounter;
    /** Appended to the names of the generated code of a lambda inside another body, so that they do not collide. */
    private final String suffix;
    private final String resultType;
    private final boolean voidResult;
    /** Whether the body produces a stream: a stream method, or a lambda whose target returns a Flow.Publisher. */
    private final boolean stream;
    /** The type of the items of a stream, or null. */
    private final String itemType;
    private Map<Integer, String> activeSnapshotNames = new HashMap<>();
    private int renderId;
    /** More than 0 while a local class that is moved before the frame is rendered. */
    private int localClassDepth;
    /** The names of the local classes that copy variables of the frame, or extend one that does. */
    private final Set<String> capturingTypes = new HashSet<>();
    /** The ids of the renamed local classes that this body moves, and the new names of their constructors. */
    private final Set<Integer> renamedTypes = new HashSet<>();
    private final Map<Integer, String> constructorNames = new HashMap<>();
    /** By variable: the supplier, declared before the local classes, that reads it from the frame. */
    private final Map<Integer, String> suppliers = new LinkedHashMap<>();
    /** Statements that set the suppliers once the frame exists. */
    private final List<String> frameSetup = new ArrayList<>();
    /** By variable: the field of the local class being rendered that holds its copy. */
    private Map<Integer, String> classCaptures = Map.of();
    private final CommonTokenStream tokens;
    private final String nl;
    private final String stateIndent;
    private final List<Diagnostic> diagnostics = new ArrayList<>();

    private final List<int[]> awaitRanges = new ArrayList<>();
    private final Map<Integer, TerminalNode> terminals = new HashMap<>();
    private final Set<Integer> assignedVariables = new HashSet<>();
    private final Set<Integer> assignmentTokens = new HashSet<>();
    /** The assignments {@code x = e} of a variable, outside lambdas and classes, by their expression. */
    private final Map<BinaryOperatorExpressionContext, Variable> simpleAssignments = new LinkedHashMap<>();
    private final Map<Integer, List<Replacement>> replacements = new HashMap<>();
    private final Set<Replacement> suppressed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean copyRender;

    private final List<String> fields = new ArrayList<>();
    private final List<Integer> fieldLines = new ArrayList<>(); // the source line of each field
    private final List<Integer> constantLines = new ArrayList<>();
    private final Set<String> fieldNames = new HashSet<>();
    private final Map<Integer, String> hoisted = new HashMap<>();
    private final Map<Integer, String> hoistedTypes = new HashMap<>();
    /** The type to cast a variable back to where it is read, for variables kept as the first bound of their type. */
    private final Map<Integer, String> casts = new HashMap<>();
    private final Map<String, String> tempCasts = new HashMap<>();
    private final Map<Integer, String> constants = new HashMap<>();
    private final List<String> constantDeclarations = new ArrayList<>();
    /** The indexes in {@code constantDeclarations} of local classes. */
    private final Set<Integer> localClassLines = new HashSet<>();
    private int temps;
    private int awaits;
    private int finallies;
    private int snapshots;
    private boolean usesHandlers;
    private String assertionsField;
    /** Pattern bindings of a switch label whose test is part of the text being rendered: the local that holds them. */
    private final Map<Integer, String> activeBindings = new HashMap<>();

    private final List<State> states = new ArrayList<>();
    private final List<State> deferred = new ArrayList<>();
    private final Map<String, Integer> trampolines = new HashMap<>();
    private final List<Scope> scopes = new ArrayList<>();
    private final List<String> pendingSnapshots = new ArrayList<>();
    private CopiedStatement copy;
    private int copies;
    private RenderRoot renderRoot;
    private final Map<Integer, Integer> renderedBy = new HashMap<>();
    private int renders;
    private int labels;
    private int returnLabel = -1;
    private Region region = new Region(-1);
    private State current;
    private boolean terminated = true;
    private String from = "";
    private int sourceLine = -1;
    private int sourceEndLine = -1;

    private StateMachineGenerator(ParsedUnit unit, AsyncMethod method, SemanticModel model,
                                  StateMachineGenerator parent, List<AsyncMethod> allBodies, int[] lambdaCounter) {
        this.unit = unit;
        this.method = method;
        this.model = model;
        this.parent = parent;
        this.allBodies = allBodies;
        this.lambdaCounter = lambdaCounter;
        this.suffix = parent == null ? "" : "$" + (++lambdaCounter[0]);
        this.tokens = unit.tokens();
        this.nl = unit.source().text().contains("\r\n") ? "\r\n" : "\n";
        if (method.isLambda()) {
            SemanticModel.LambdaResult result = model.lambdaResult(method.name());
            this.stream = result.stream();
            this.itemType = stream ? result.type().orElse("java.lang.Object") : null;
            if (stream) {
                // The body of a stream is a Void body; its completion ends the stream.
                this.resultType = "java.lang.Void";
                this.voidResult = true;
            } else {
                this.resultType = result.type().orElse("java.lang.Object");
                // A body that returns values completes with them, also with a Void result: they are evaluated.
                this.voidResult = result.isVoid() && method.expressionBody() == null
                        && method.returns().stream().allMatch(r -> r.expression().isEmpty());
            }
            if (result.type().isEmpty()) {
                notDenotable(method.name(), stream ? "the item type of this async stream lambda"
                        : "the result type of this async lambda");
            }
        } else if (method.stream()) {
            this.stream = true;
            this.itemType = method.resultType();
            // The body of a stream is a Void body; its completion ends the stream.
            this.resultType = "java.lang.Void";
            this.voidResult = true;
        } else {
            this.stream = false;
            this.itemType = null;
            this.resultType = method.resultType();
            this.voidResult = method.voidResult();
        }
        this.stateIndent = baseIndentation() + INDENT.repeat(stream ? 7 : 6);
    }

    /** The indentation of the line of a method declaration; of the line a lambda starts on. */
    private String baseIndentation() {
        return method.isLambda() ? lineIndentation(method.declaration().getStart())
                : indentationOf(method.declaration().getStart());
    }

    private String lineIndentation(Token t) {
        String text = unit.source().text();
        int lineStart = t.getStartIndex();
        while (lineStart > 0 && text.charAt(lineStart - 1) != '\n' && text.charAt(lineStart - 1) != '\r') {
            lineStart--;
        }
        int end = lineStart;
        while (end < text.length() && (text.charAt(end) == ' ' || text.charAt(end) == '\t')) {
            end++;
        }
        return text.substring(lineStart, end);
    }

    /** Records the edits for {@code method} in the default program of {@code rewriter}; returns any errors. */
    public static List<Diagnostic> transform(ParsedUnit unit, AsyncMethod method, SemanticModel model,
                                             TokenStreamRewriter rewriter) {
        return transform(unit, method, model, rewriter, null);
    }

    /**
     * Like {@link #transform(ParsedUnit, AsyncMethod, SemanticModel, TokenStreamRewriter)}, and records the source
     * lines of the generated code in {@code recorder}, which the text of the rewriter must then be passed through.
     */
    public static List<Diagnostic> transform(ParsedUnit unit, AsyncMethod method, SemanticModel model,
                                             TokenStreamRewriter rewriter, SourceMapRecorder recorder) {
        return transform(unit, method, model, rewriter, recorder, List.of(method));
    }

    /**
     * Like {@link #transform(ParsedUnit, AsyncMethod, SemanticModel, TokenStreamRewriter, SourceMapRecorder)};
     * {@code allBodies} are all the async bodies of the file, so that the async lambdas inside {@code method} are
     * generated with it.
     */
    public static List<Diagnostic> transform(ParsedUnit unit, AsyncMethod method, SemanticModel model,
                                             TokenStreamRewriter rewriter, SourceMapRecorder recorder,
                                             List<AsyncMethod> allBodies) {
        StateMachineGenerator g = new StateMachineGenerator(unit, method, model, null, allBodies, new int[1]);
        Body body = g.generate();
        if (g.diagnostics.isEmpty()) {
            for (Token async : method.asyncModifiers()) {
                Token stop = method.modifierStop(async);
                rewriter.delete(async, stop);
                Token next = unit.tokens().get(stop.getTokenIndex() + 1);
                if (next.getType() == JavaAsyncLexer.WS) {
                    long breaks = next.getText().chars().filter(c -> c == '\n').count();
                    if (recorder != null && breaks > 0) {
                        rewriter.replace(next, recorder.removedLines((int) breaks));
                    } else {
                        rewriter.delete(next);
                    }
                }
            }
            rewriter.replace(method.body().getStart(), method.body().getStop(), recorder == null ? body.text()
                    : recorder.wrap(body, method.body().getStop().getLine()));
        }
        return g.diagnostics;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Driver

    private Body generate() {
        for (AwaitExpressionContext a : method.awaits()) {
            awaitRanges.add(new int[] {a.getStart().getTokenIndex(), a.getStop().getTokenIndex()});
        }
        for (JavaAsyncParser.EnhancedForControlContext loop : method.awaitLoops()) {
            awaitRanges.add(new int[] {loop.getStart().getTokenIndex(), loop.getStop().getTokenIndex()});
        }
        for (JavaAsyncParser.YieldReturnContext y : method.yieldReturns()) {
            awaitRanges.add(new int[] {y.getStart().getTokenIndex(), y.getStop().getTokenIndex()});
        }
        collectTerminals(method.body());
        collectAssignedVariables();
        List<String> parameterNames = hoistParameters();
        registerJumpRewrites();
        registerYieldRewrites();
        registerBindingHoists();
        registerAssignmentCopies();
        registerNestedLambdas();

        if (stream) {
            declareEmitterClass(method.name().getLine());
        }
        begin(label());
        if (method.expressionBody() != null) {
            expressionBody(method.expressionBody());
        } else {
            blockStatements(method.statements());
        }
        if (!terminated) {
            if (voidResult) {
                gen("$result.complete(null);\nreturn;");
            } else {
                gen("throw new java.lang.IllegalStateException(\"Missing return\");");
            }
            terminated = true;
        }
        if (returnLabel >= 0) {
            region = new Region(-1);
            begin(returnLabel);
            gen("$result.complete(" + (voidResult ? "null" : RETVAL) + ");\nreturn;");
            terminated = true;
        }
        checkUnhoistedBindings();
        return assemble(parameterNames);
    }

    /** The expression body of a lambda is the value it returns. */
    private void expressionBody(ExpressionContext e) {
        from = indentationOf(e.getStart());
        sourceLine = e.getStart().getLine();
        sourceEndLine = e.getStop().getLine();
        returnStatement(expr(e));
    }

    /**
     * An async lambda, or an async method of a local or anonymous class, inside this body is generated as a body of
     * its own, where it appears in the text. It reads the variables of this body that it captures through the
     * copies that this body makes.
     */
    private void registerNestedLambdas() {
        for (AsyncMethod nested : allBodies) {
            if (AsyncValidator.enclosingBody(nested, allBodies) == method) {
                addReplacement(nested.declaration(), true, () -> nestedText(nested));
            }
        }
    }

    private String nestedText(AsyncMethod nested) {
        StateMachineGenerator g = new StateMachineGenerator(unit, nested, model, this, allBodies, lambdaCounter);
        Body body = g.generate();
        for (Diagnostic d : g.diagnostics) {
            if (!diagnostics.contains(d)) {
                diagnostics.add(d);
            }
        }
        String header = nested.isLambda()
                ? plainText(nested.parameters().getStart().getTokenIndex(), nested.body().getStart().getTokenIndex() - 1)
                : methodHeader(nested);
        return header + withSourceLines(renameSynthetic(body.text(), g.suffix), body.sourceLines());
    }

    /** The declaration of an async method up to its body, without the {@code async} modifiers. */
    private String methodHeader(AsyncMethod m) {
        Set<Integer> removed = new HashSet<>();
        for (Token async : m.asyncModifiers()) {
            Token stop = m.modifierStop(async);
            for (int i = async.getTokenIndex(); i <= stop.getTokenIndex(); i++) {
                removed.add(i);
            }
            Token next = tokens.get(stop.getTokenIndex() + 1);
            if (next.getType() == JavaAsyncLexer.WS) {
                removed.add(next.getTokenIndex());
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = m.declaration().getStart().getTokenIndex(); i < m.body().getStart().getTokenIndex(); i++) {
            if (!removed.contains(i)) {
                sb.append(tokenText(tokens.get(i)));
            }
        }
        return sb.toString();
    }

    /** White space with line breaks, each preceded by the mark of the source line that the break ends. */
    private static String markLines(String text, int firstLine) {
        StringBuilder sb = new StringBuilder();
        int line = firstLine;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                int cr = sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r' ? 1 : 0;
                sb.insert(sb.length() - cr, "" + LINE_OPEN + line + LINE_CLOSE);
                line++;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** Marks the end of each line of generated text with its source line, for the lines of {@link #emit}. */
    private static String withSourceLines(String text, List<Integer> sourceLines) {
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            boolean cr = line.endsWith("\r");
            sb.append(cr ? line.substring(0, line.length() - 1) : line);
            if (i < sourceLines.size()) {
                sb.append(LINE_OPEN).append(sourceLines.get(i)).append(LINE_CLOSE);
            }
            sb.append(cr ? "\r" : "");
            if (i < lines.length - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * The names of the generated code of a lambda inside another body get a suffix: they start with a '$' and have
     * no other, which those of lambdas nested in it do. Literals and comments are left alone.
     */
    private static String renameSynthetic(String text, String suffix) {
        StringBuilder sb = new StringBuilder(text.length() + 64);
        int n = text.length();
        for (int i = 0; i < n; ) {
            char c = text.charAt(i);
            int end;
            if (text.startsWith("//", i)) {
                end = text.indexOf('\n', i);
                end = end < 0 ? n : end;
            } else if (text.startsWith("/*", i)) {
                end = text.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
            } else if (text.startsWith("\"\"\"", i)) {
                end = i + 3;
                while (end < n && !text.startsWith("\"\"\"", end)) {
                    end += text.charAt(end) == '\\' ? 2 : 1;
                }
                end = Math.min(end + 3, n);
            } else if (c == '"' || c == '\'') {
                end = i + 1;
                while (end < n && text.charAt(end) != c) {
                    end += text.charAt(end) == '\\' ? 2 : 1;
                }
                end = Math.min(end + 1, n);
            } else if (Character.isJavaIdentifierStart(c)) {
                end = i + 1;
                while (end < n && Character.isJavaIdentifierPart(text.charAt(end))) {
                    end++;
                }
                String word = text.substring(i, end);
                sb.append(word);
                if (c == '$' && word.indexOf('$', 1) < 0) {
                    sb.append(suffix);
                }
                i = end;
                continue;
            } else {
                end = i + 1;
            }
            sb.append(text, i, end);
            i = end;
        }
        return sb.toString();
    }

    /** The text of a replaced method body, and the source line of each of its lines. */
    record Body(String text, List<Integer> sourceLines) {
    }

    /** Lines of the new method body, each with the source line it comes from. */
    private final class BodyLines {
        private final StringBuilder text = new StringBuilder();
        private final List<Integer> sources = new ArrayList<>();
        private final int scaffolding = method.name().getLine();

        /** Generated code, which belongs to the method as a whole. */
        void add(String line) {
            add(line, scaffolding);
        }

        void add(String line, int sourceLine) {
            text.append(line);
            for (int i = line.indexOf('\n'); i >= 0; i = line.indexOf('\n', i + 1)) {
                sources.add(sourceLine); // a line of text that contains line breaks
            }
            sources.add(sourceLine);
        }

        /** Ends the line. */
        void end() {
            text.append(nl);
        }

        void line(String line, int sourceLine) {
            add(line, sourceLine);
            end();
        }

        void line(String line) {
            add(line);
            end();
        }
    }

    private Body assemble(List<String> parameterNames) {
        String base = baseIndentation();
        String outer = base + INDENT;
        String i1 = stream ? outer + INDENT : outer;
        String i2 = i1 + INDENT;
        String i3 = i2 + INDENT;
        String i4 = i3 + INDENT;
        String i5 = i4 + INDENT;
        BodyLines b = new BodyLines();
        b.line("{");
        b.line(outer + "// JavaAsync: state machine for "
                + (method.isLambda() ? "an async lambda" : "async method '" + method.name().getText() + "'")
                + ". Variables used across 'await' are fields of $Frame.");
        if (stream) {
            b.line(outer + "// The stream is cold: each subscriber runs the body, once it has requested an item.");
            b.line(outer + "return $subscriber -> {");
            b.line(i1 + "java.util.Objects.requireNonNull($subscriber, \"subscriber\");");
        }
        for (int i = 0; i < constantDeclarations.size(); i++) {
            // A constant, or a local class, which is source text with the lines of the source it comes from.
            String[] lines = (i1 + constantDeclarations.get(i).replace(VERBATIM_LINE, "")).split("\r?\n", -1);
            int previous = constantLines.get(i) - 1;
            for (int k = 0; k < lines.length; k++) {
                String l = lines[k];
                // The lines of a local class are those of the source; a constant is on one source line.
                // A line of a local class with no mark follows the line before it.
                int mapped = localClassLines.contains(i) ? previous + 1 : constantLines.get(i);
                java.util.regex.Matcher mark = LINE_MARK.matcher(l);
                if (mark.find()) {
                    mapped = Integer.parseInt(mark.group(1));
                    if (parent == null) {
                        l = mark.replaceAll("");
                    }
                }
                b.line(l, mapped);
                previous = mapped;
            }
        }
        b.line(i1 + "final class $Frame {");
        b.line(i2 + "int $state;");
        b.line(i2 + "java.lang.Runnable $step;");
        b.line(i2 + "java.lang.Throwable $error;");
        if (usesHandlers) {
            b.line(i2 + "java.lang.Throwable $exception;");
        }
        if (returnLabel >= 0 && !voidResult) {
            b.line(i2 + resultType + " $retval;");
        }
        for (int i = 0; i < fields.size(); i++) {
            b.line(i2 + fields.get(i), fieldLines.get(i));
        }
        b.line(i1 + "}");
        b.line(i1 + "final $Frame $frame = new $Frame();");
        for (String setup : frameSetup) {
            b.line(i1 + setup);
        }
        for (String p : parameterNames) {
            b.line(i1 + "$frame." + p + " = " + p + ';');
        }
        b.line(i1 + "final java.util.concurrent.CompletableFuture<" + resultType
                + "> $result = new java.util.concurrent.CompletableFuture<>();");
        if (stream) {
            b.line(i1 + "final $Emitter<" + itemType + "> $out = new $Emitter<" + itemType
                    + ">($subscriber);");
        }
        // Casting to an intersection with a parameterized bound is unchecked: the value was of that type.
        boolean unchecked = Stream.concat(casts.values().stream(), tempCasts.values().stream())
                .anyMatch(c -> c.indexOf('<') >= 0);
        b.line(i1 + (unchecked ? "@SuppressWarnings(\"unchecked\") final java.lang.Runnable $run = () -> {"
                : "$frame.$step = () -> {"));
        b.line(i2 + "$machine:");
        b.line(i2 + "for (;;) {");
        b.line(i3 + "try {");
        b.line(i4 + "switch ($frame.$state) {");
        List<State> all = new ArrayList<>(states);
        all.addAll(deferred);
        for (State s : all) {
            StringBuilder head = new StringBuilder(i5);
            for (int i = 0; i < s.ids.size(); i++) {
                head.append(i == 0 ? "" : " ").append("case ").append(s.ids.get(i)).append(':');
            }
            head.append(" {");
            if (s.line > 0) {
                head.append(" // line ").append(s.line);
            }
            int headLine = s.line > 0 ? s.line : b.scaffolding;
            b.line(head.toString(), headLine);
            for (int i = 0; i < s.sourceLines.size(); i++) {
                b.sources.add(s.sourceLines.get(i));
            }
            b.text.append(parent != null ? s.code : s.code.toString().replace(VERBATIM_LINE, ""));
            b.line(i5 + "}", s.sourceLines.isEmpty() ? headLine : s.sourceLines.get(s.sourceLines.size() - 1));
        }
        b.line(i5 + "default:");
        b.line(i5 + INDENT + "throw new java.lang.IllegalStateException(\"Invalid state \" + $frame.$state);");
        b.line(i4 + "}");
        b.line(i3 + "} catch (java.lang.Throwable $t) {");
        Map<Integer, List<Integer>> byHandler = new TreeMap<>();
        for (State s : all) {
            if (s.handler >= 0) {
                byHandler.computeIfAbsent(s.handler, h -> new ArrayList<>()).addAll(s.ids);
            }
        }
        if (!byHandler.isEmpty()) {
            b.line(i4 + "switch ($frame.$state) {");
            for (Map.Entry<Integer, List<Integer>> e : byHandler.entrySet()) {
                for (int id : e.getValue()) {
                    b.line(i5 + "case " + id + ':');
                }
                b.line(i5 + INDENT + "$frame.$exception = $t;");
                b.line(i5 + INDENT + "$frame.$state = " + e.getKey() + ';');
                b.line(i5 + INDENT + "continue $machine;");
            }
            b.line(i4 + '}');
        }
        b.line(i4 + "$result.completeExceptionally($t);");
        b.line(i4 + "return;");
        b.line(i3 + '}');
        b.line(i2 + '}');
        b.line(i1 + "};");
        if (unchecked) {
            b.line(i1 + "$frame.$step = $run;");
        }
        if (stream) {
            b.line(i1 + "$result.whenComplete(($v, $e) -> $out.end($e));");
            b.line(i1 + "$out.open($frame.$step);");
            b.line(outer + "};");
        } else {
            b.line(i1 + "$frame.$step.run();");
            b.line(i1 + "return $result;");
        }
        // The last line continues the source line of the method's closing brace.
        b.add(base + '}', method.body().getStop().getLine());
        return new Body(b.text.toString(), b.sources);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Statements

    private void blockStatements(List<BlockStatementContext> statements) {
        for (BlockStatementContext s : statements) {
            blockStatement(s);
        }
    }

    private void blockStatement(BlockStatementContext s) {
        String savedFrom = from;
        int savedLine = sourceLine;
        int savedEndLine = sourceEndLine;
        from = indentationOf(s.getStart());
        sourceLine = s.getStart().getLine();
        sourceEndLine = s.getStop().getLine();
        try {
            if (s.localTypeDeclaration() == null) {
                appendLeadingComments(s);
            }
            if (s.localVariableDeclaration() != null) {
                declaration(s.localVariableDeclaration());
            } else if (s.localTypeDeclaration() != null) {
                localType(s.localTypeDeclaration());
            } else {
                statement(s.statement());
            }
        } finally {
            from = savedFrom;
            sourceLine = savedLine;
            sourceEndLine = savedEndLine;
        }
    }

    private void statement(StatementContext s) {
        if (!containsAwait(s)) {
            if (s.RETURN() != null) {
                returnStatement(s.expression().isEmpty() ? null : render(s.expression(0)));
            } else if (s.BREAK() != null || s.CONTINUE() != null) {
                String code = jumpTo(resolveTarget(s), s.BREAK() != null);
                gen(code != null ? code : "throw new java.lang.IllegalStateException(\"Invalid jump\");");
                terminated = true;
            } else if (s.THROW() != null) {
                line(render(s));
                terminated = true;
            } else if (s.YIELD() != null) {
                yieldStatement(s);
            } else if (s.SEMI() != null && s.getChildCount() == 1) {
                return;
            } else {
                verbatim(s);
            }
            return;
        }
        if (s.blockLabel != null) {
            blockStatements(s.blockLabel.blockStatement());
        } else if (s.IF() != null) {
            ifStatement(s);
        } else if (s.WHILE() != null && s.DO() == null) {
            whileStatement(s);
        } else if (s.DO() != null) {
            doStatement(s);
        } else if (s.FOR() != null) {
            forStatement(s);
        } else if (s.TRY() != null) {
            tryStatement(s);
        } else if (s.SWITCH() != null) {
            switchStatement(s);
        } else if (s.switchExpression() != null) {
            arrowSwitchStatement(s, s.switchExpression());
        } else if (s.statementExpression instanceof JavaAsyncParser.ExpressionSwitchContext es) {
            arrowSwitchStatement(s, es.switchExpression());
        } else if (s.YIELD() != null) {
            yieldStatement(s);
        } else if (s.ASSERT() != null) {
            assertStatement(s);
        } else if (s.yieldReturn() != null) {
            yieldReturnStatement(s.yieldReturn());
        } else if (s.RETURN() != null) {
            returnStatement(expr(s.expression(0)));
        } else if (s.THROW() != null) {
            line("throw " + expr(s.expression(0)) + ";");
            terminated = true;
        } else if (s.statementExpression != null) {
            expressionStatement(s.statementExpression);
        } else if (s.identifierLabel != null) {
            labeledStatement(s);
        } else {
            unsupported(firstAwait(s), "'await' inside a '" + s.getStart().getText() + "' statement");
        }
    }

    /**
     * A statement without await. Wrapped in {@code if (true)} where it might not complete normally. Jumps out of it
     * that must first run its own finally blocks, resource closes or monitor exits leave it by {@code break $copyN}
     * and are taken after it, with the state unchanged until then, so that an exception from that cleanup code is
     * handled where the statement is.
     */
    private void verbatim(StatementContext s) {
        CopiedStatement saved = copy;
        CopiedStatement c = new CopiedStatement(s, copies++);
        copy = c;
        String text;
        try {
            text = render(s);
        } finally {
            copy = saved;
        }
        boolean mayNotComplete = s.blockLabel != null || s.ELSE() != null || s.WHILE() != null || s.DO() != null
                || s.FOR() != null || s.TRY() != null || s.SWITCH() != null || s.switchExpression() != null
                || s.statementExpression instanceof JavaAsyncParser.ExpressionSwitchContext
                || s.SYNCHRONIZED() != null || s.identifierLabel != null;
        String statement = mayNotComplete ? "if (true) " + text : text;
        if (c.jumps.isEmpty()) {
            line(statement);
            return;
        }
        // $copyN: { $jumpN_1: { $jumpN_2: { STATEMENT break $copyN; } jump 2 } jump 1 }: the last break taken wins.
        for (String slot : c.slots) {
            gen(slot);
        }
        gen("$copy" + c.id + ": {");
        int m = c.jumps.size();
        for (int k = 1; k <= m; k++) {
            gen(INDENT.repeat(k) + "$jump" + c.id + "_" + k + ": {");
        }
        String indent = INDENT.repeat(m + 1);
        line(indent + statement.replace("\n" + from, "\n" + from + indent));
        gen(indent + "break $copy" + c.id + ";");
        for (int k = m; k >= 1; k--) {
            gen(INDENT.repeat(k) + "}");
            gen(INDENT.repeat(k) + c.jumps.get(k - 1));
        }
        gen("}");
    }

    /** A copied statement being rendered, with the jumps out of it that wait for its cleanup code. */
    private static final class CopiedStatement {
        final StatementContext root;
        final int id;
        final List<String> jumps = new ArrayList<>();
        /** Declarations of the values of deferred returns, one for each, as a return may be abandoned. */
        final List<String> slots = new ArrayList<>();

        CopiedStatement(StatementContext root, int id) {
            this.root = root;
            this.id = id;
        }
    }

    /** Code for a jump out of the copied statement; deferred if it must run cleanup code of that statement first. */
    private String copiedJump(StatementContext jump, String code) {
        if (copy == null || !crossesCleanup(jump, copy.root)) {
            return "{ " + code + " }";
        }
        copy.jumps.add(code);
        return "{ break $jump" + copy.id + "_" + copy.jumps.size() + "; }";
    }

    /** Whether leaving {@code root} from {@code jump} runs a finally block, resource close or monitor exit. */
    private static boolean crossesCleanup(StatementContext jump, StatementContext root) {
        ParseTree from = jump;
        for (ParseTree c = jump.getParent(); c != null; from = c, c = c.getParent()) {
            if (c instanceof StatementContext st) {
                if (st.SYNCHRONIZED() != null
                        || st.TRY() != null && (st.finallyBlock() != null || st.resourceSpecification() != null)
                                && from != st.finallyBlock()) {
                    return true;
                }
                if (st == root) {
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * A local class declared in a block that is lowered cannot stay where it is: the states are separate blocks. It is
     * declared before the frame, with the constants, where the frame's fields and every state can name it. There it
     * can use only what is in scope there: constants, the parameters and the variables of the body around a lambda.
     *
     * <p>A variable that the frame keeps, and the class uses, is copied when an instance is created, as Java copies a
     * captured variable: the class gets a blank final field, which an instance initializer fills from the frame, through
     * a supplier that is declared before the class (the frame does not exist there yet) and set once the frame does.
     * That is exact where the creation happens in the body itself, so where the frame still holds the value of the
     * block that the class was declared in; the other cases are reported.
     *
     * <p>A class whose simple name is also that of another type of the body gets a name of its own, by javac's
     * symbol resolution, wherever it is named.
     */
    private void localType(JavaAsyncParser.LocalTypeDeclarationContext d) {
        Token name = typeName(d);
        JavaAsyncParser.ClassDeclarationContext cls = d.classDeclaration();
        int from = d.getStart().getStartIndex();
        int to = d.getStop().getStopIndex();
        Map<Integer, Variable> captured = new LinkedHashMap<>();
        for (int i = d.getStart().getTokenIndex(); i <= d.getStop().getTokenIndex(); i++) {
            Token t = tokens.get(i);
            Variable v = t.getChannel() == Token.DEFAULT_CHANNEL ? model.reference(t) : null;
            if (v == null || v.declarationOffset() >= from && v.declarationOffset() <= to) {
                continue;
            }
            boolean visibleBeforeFrame = !declaredHere(v) || constants.containsKey(v.id())
                    || v.kind() == ElementKind.PARAMETER;
            if (visibleBeforeFrame) {
                continue;
            }
            String problem = capturedProblem(cls, v, terminals.get(i));
            if (problem != null) {
                error(DiagnosticCode.LOCAL_TYPE_IN_ASYNC, t, "local class '" + name.getText() + "' uses the local"
                        + " variable '" + v.name() + "', which the state machine keeps in its frame, and " + problem);
                return;
            }
            captured.putIfAbsent(v.id(), v);
        }
        boolean extendsCapturing = cls != null && cls.EXTENDS() != null && namesCapturingType(cls.typeType());
        if (!captured.isEmpty() || extendsCapturing) {
            capturingTypes.add(name.getText());
            Token use = mentionInsideCode(name.getText());
            if (use != null) {
                error(DiagnosticCode.LOCAL_TYPE_IN_ASYNC, use, "local class '" + name.getText() + "' takes the value"
                        + " of the variables it uses from the frame when an instance is created, which is right only"
                        + " in the async body itself: it is named inside a lambda or a class, or in a constructor reference, where an instance"
                        + " would take the value the frame holds then, not the one the lambda or class captured");
                return;
            }
        }
        SemanticModel.TypeRename rename = model.typeRename(name);
        if (rename != null && d.recordDeclaration() != null) {
            error(DiagnosticCode.LOCAL_TYPE_IN_ASYNC, name, "local record '" + name.getText() + "' has the same name"
                    + " as another type of the body: it would have to be renamed, and the toString() of a record"
                    + " contains its simple name");
            return;
        }
        if (rename != null) {
            renamedTypes.add(rename.id());
            collectConstructorNames(d, rename.name());
        }
        Map<Integer, String> fieldNames = new LinkedHashMap<>();
        StringBuilder declarations = new StringBuilder();
        StringBuilder initializer = new StringBuilder();
        for (Variable v : captured.values()) {
            String supplier = suppliers.computeIfAbsent(v.id(), id -> {
                String g = v.name() + "$g" + snapshots++ + suffix;
                constantLines.add(name.getLine());
                constantDeclarations.add("final java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<"
                        + boxed(hoistedTypes.get(id)) + ">> " + g + " = new java.util.concurrent.atomic.AtomicReference<>();");
                frameSetup.add(g + ".set(() -> $frame." + hoisted.get(id) + ");");
                return g;
            });
            String f = v.name() + "$f" + snapshots++ + suffix;
            fieldNames.put(v.id(), f);
            declarations.append("final ").append(hoistedTypes.get(v.id())).append(' ').append(f).append("; ");
            initializer.append(f).append(" = ").append(supplier).append(".get().get(); ");
        }
        if (!captured.isEmpty()) {
            int open = cls.classBody().getStart().getTokenIndex();
            String opening = "{ " + declarations + "{ " + initializer + "}";
            replacements.computeIfAbsent(open, k -> new ArrayList<>()).add(new Replacement(open, true, () -> opening));
        }
        Map<Integer, String> savedCaptures = classCaptures;
        classCaptures = fieldNames;
        localClassDepth++;
        try {
            localClassLines.add(constantDeclarations.size());
            constantLines.add(name.getLine());
            // The last line has no line break to carry its mark.
            constantDeclarations.add(render(d) + LINE_OPEN + d.getStop().getLine() + LINE_CLOSE);
        } finally {
            localClassDepth--;
            classCaptures = savedCaptures;
        }
    }

    /** Whether the superclass named by the type, before its type arguments, is a local class that copies variables. */
    private boolean namesCapturingType(JavaAsyncParser.TypeTypeContext type) {
        for (int i = type.getStart().getTokenIndex(); i <= type.getStop().getTokenIndex(); i++) {
            Token t = tokens.get(i);
            if (t.getText().equals("<")) {
                break;
            }
            if (t.getType() == JavaAsyncLexer.IDENTIFIER && capturingTypes.contains(t.getText())) {
                return true;
            }
        }
        return false;
    }

    /** Whether the node is the type of a constructor reference {@code T::new}: it creates an instance later. */
    private static boolean isInConstructorReference(ParseTree node) {
        for (ParseTree c = node.getParent(); c != null; c = c.getParent()) {
            if (c instanceof JavaAsyncParser.MethodReferenceExpressionContext m) {
                return m.NEW() != null;
            }
            if (c instanceof JavaAsyncParser.StatementContext || c instanceof JavaAsyncParser.BlockStatementContext) {
                return false;
            }
        }
        return false;
    }

    /** Why the class cannot take a copy of the variable at the reference, or null if it can. */
    private String capturedProblem(JavaAsyncParser.ClassDeclarationContext cls, Variable v, TerminalNode reference) {
        if (cls == null) {
            return "a local record, enum or interface cannot capture a variable";
        }
        if (!hoisted.containsKey(v.id()) || casts.containsKey(v.id())) {
            return "its type is not one that a field can hold as it is";
        }
        if (cls.EXTENDS() != null) {
            return "it extends a class: the constructor of that class runs before the copy is taken, and could"
                    + " reach the variable through a method that the class overrides";
        }
        for (ParseTree p = reference == null ? null : reference.getParent(); p != null && p != cls;
                p = p.getParent()) {
            if (p instanceof JavaAsyncParser.MethodCallContext call && (call.THIS() != null || call.SUPER() != null)) {
                return "the variable is used in the arguments of 'this(...)' or 'super(...)', which run before the"
                        + " copy is taken";
            }
        }
        return null;
    }

    /** The first token inside a lambda or class body of the async body that names the type, or null. */
    private Token mentionInsideCode(String type) {
        for (int i = method.body().getStart().getTokenIndex(); i <= method.body().getStop().getTokenIndex(); i++) {
            Token t = tokens.get(i);
            TerminalNode node = terminals.get(i);
            if (t.getType() == JavaAsyncLexer.IDENTIFIER && t.getText().equals(type) && node != null
                    && (isCaptured(node) || isInConstructorReference(node)) && !isConstructorName(node)) {
                return t;
            }
        }
        return null;
    }

    private static boolean isConstructorName(TerminalNode node) {
        return node.getParent() instanceof JavaAsyncParser.IdentifierContext id
                && (id.getParent() instanceof JavaAsyncParser.ConstructorDeclarationContext
                || id.getParent() instanceof JavaAsyncParser.CompactConstructorDeclarationContext);
    }

    /** The constructors of a renamed class are named like it: they are not found by javac's resolution. */
    private void collectConstructorNames(JavaAsyncParser.LocalTypeDeclarationContext d, String name) {
        List<ParseTree> members = new ArrayList<>();
        if (d.classDeclaration() != null) {
            members.addAll(d.classDeclaration().classBody().children);
        } else if (d.recordDeclaration() != null) {
            members.addAll(d.recordDeclaration().recordBody().children);
        } else if (d.enumDeclaration() != null && d.enumDeclaration().enumBodyDeclarations() != null) {
            members.addAll(d.enumDeclaration().enumBodyDeclarations().children);
        }
        for (ParseTree m : members) {
            if (m instanceof JavaAsyncParser.CompactConstructorDeclarationContext c) {
                constructorNames.put(c.identifier().getStart().getTokenIndex(), name);
            } else if (m instanceof JavaAsyncParser.ClassBodyDeclarationContext cbd && cbd.memberDeclaration() != null) {
                JavaAsyncParser.ConstructorDeclarationContext c = cbd.memberDeclaration().constructorDeclaration();
                if (c == null && cbd.memberDeclaration().genericConstructorDeclaration() != null) {
                    c = cbd.memberDeclaration().genericConstructorDeclaration().constructorDeclaration();
                }
                if (c != null) {
                    constructorNames.put(c.identifier().getStart().getTokenIndex(), name);
                }
            }
        }
    }

    /** Whether the type is a renamed local class of this body or of the body around it. */
    private boolean isRenamed(int id) {
        return renamedTypes.contains(id) || parent != null && parent.isRenamed(id);
    }

    /** The text of a token of the source: a renamed local class is written under its new name. */
    private String tokenText(Token t) {
        String constructor = constructorNames.get(t.getTokenIndex());
        if (constructor != null) {
            return constructor;
        }
        SemanticModel.TypeRename rename = t.getChannel() == Token.DEFAULT_CHANNEL ? model.typeRename(t) : null;
        return rename != null && isRenamed(rename.id()) ? rename.name() : t.getText();
    }

    private static String boxed(String type) {
        return UNBOXED.entrySet().stream().filter(e -> e.getValue().equals(type)).map(Map.Entry::getKey).findFirst()
                .orElse(type);
    }

    private static Token typeName(JavaAsyncParser.LocalTypeDeclarationContext d) {
        if (d.classDeclaration() != null) {
            return d.classDeclaration().identifier().getStart();
        }
        if (d.interfaceDeclaration() != null) {
            return d.interfaceDeclaration().identifier().getStart();
        }
        if (d.recordDeclaration() != null) {
            return d.recordDeclaration().identifier().getStart();
        }
        return d.enumDeclaration().identifier().getStart();
    }

    private void declaration(JavaAsyncParser.LocalVariableDeclarationContext d) {
        if (d.VAR() != null) {
            if (constant(d.identifier().getStart(), null, d.expression())) {
                return;
            }
            String field = hoist(d.identifier().getStart(), null);
            line(field + " = " + expr(d.expression()) + ";");
            return;
        }
        String typeText = plainText(d.typeType());
        for (JavaAsyncParser.VariableDeclaratorContext v : d.variableDeclarators().variableDeclarator()) {
            String type = typeText + dims(v.variableDeclaratorId());
            if (constant(v.variableDeclaratorId().identifier().getStart(), type, v.variableInitializer())) {
                continue;
            }
            String field = hoist(v.variableDeclaratorId().identifier().getStart(), type);
            JavaAsyncParser.VariableInitializerContext init = v.variableInitializer();
            if (init == null) {
                continue;
            }
            String value = init.arrayInitializer() != null
                    ? "new " + type + " " + lowerOperands(init.arrayInitializer())
                    : expr(init.expression());
            line(field + " = " + value + ";");
        }
    }

    /**
     * A constant variable stays a constant, so that it can be used where a constant expression is required (case
     * labels, narrowing assignments): it is declared before the frame, with a name of its own.
     */
    private boolean constant(Token name, String type, ParserRuleContext initializer) {
        Variable v = model.declaration(name);
        if (v == null || !v.constant() || initializer == null) {
            return false;
        }
        // Declared at method level, so a '$' name: it must not hide a field or another variable elsewhere.
        String local = v.name() + "$k";
        for (int n = 2; constants.containsValue(local); n++) {
            local = v.name() + "$k" + n;
        }
        constants.put(v.id(), local);
        constantLines.add(name.getLine());
        constantDeclarations.add("final " + (type != null ? type : v.type().orElseThrow()) + " " + local + " = "
                + render(initializer) + ";");
        return true;
    }

    private void expressionStatement(ExpressionContext e) {
        if (e instanceof AwaitExpressionContext || e instanceof JavaAsyncParser.AwaitOnExpressionContext) {
            expr(e); // the result is not used
            return;
        }
        line(expr(e) + ";");
    }

    private void returnStatement(String value) {
        line(returnCode(value, "\n"));
        terminated = true;
    }

    /**
     * Completes the result, or with lowered finally blocks to run first, saves the value and jumps through them to
     * the state that completes the result.
     */
    private String returnCode(String value, String separator) {
        String v = value == null || voidResult ? "null" : value;
        List<FinallyScope> crossed = new ArrayList<>();
        for (int i = scopes.size() - 1; i >= 0; i--) {
            if (scopes.get(i) instanceof FinallyScope f) {
                crossed.add(f);
            }
        }
        if (crossed.isEmpty()) {
            return "$result.complete(" + v + ");" + separator + "return;";
        }
        if (returnLabel < 0) {
            returnLabel = label();
        }
        return (voidResult ? "" : RETVAL + " = " + v + ";" + separator)
                + routedJump(crossed, returnLabel);
    }

    private void ifStatement(StatementContext s) {
        String condition = expr(s.expression(0));
        boolean hasElse = s.ELSE() != null;
        int elseLabel = hasElse ? label() : -1;
        int end = label();
        line("if (!(" + condition + ")) { " + rawJump(hasElse ? elseLabel : end) + " }");
        statement(s.statement(0));
        if (hasElse) {
            if (!terminated) {
                jump(end);
            }
            begin(elseLabel);
            statement(s.statement(1));
        }
        begin(end);
    }

    private void whileStatement(StatementContext s) {
        int condition = label();
        int end = label();
        begin(condition);
        line("if (!(" + expr(s.expression(0)) + ")) { " + rawJump(end) + " }");
        loopBody(s, s.statement(0), end, condition);
        if (!terminated) {
            jump(condition);
        }
        begin(end);
    }

    private void doStatement(StatementContext s) {
        int body = label();
        int condition = label();
        int end = label();
        begin(body);
        loopBody(s, s.statement(0), end, condition);
        begin(condition);
        line("if (" + expr(s.expression(0)) + ") { " + rawJump(body) + " }");
        begin(end);
    }

    private void forStatement(StatementContext s) {
        JavaAsyncParser.ForControlContext control = s.forControl();
        if (control.enhancedForControl() != null) {
            if (control.enhancedForControl().AWAIT() != null) {
                awaitForStatement(s, control.enhancedForControl());
            } else {
                enhancedForStatement(s, control.enhancedForControl());
            }
            return;
        }
        JavaAsyncParser.ForInitContext init = control.forInit();
        if (init != null) {
            if (init.localVariableDeclaration() != null) {
                declaration(init.localVariableDeclaration());
            } else {
                for (ExpressionContext e : init.expressionList().expression()) {
                    expressionStatement(e);
                }
            }
        }
        int condition = label();
        int update = label();
        int end = label();
        begin(condition);
        if (control.expression() != null) {
            line("if (!(" + expr(control.expression()) + ")) { " + rawJump(end) + " }");
        }
        loopBody(s, s.statement(0), end, update);
        begin(update);
        if (control.forUpdate != null) {
            for (ExpressionContext e : control.forUpdate.expression()) {
                expressionStatement(e);
            }
        }
        jump(condition);
        begin(end);
    }

    private void enhancedForStatement(StatementContext s, JavaAsyncParser.EnhancedForControlContext control) {
        Token name = control.variableDeclaratorId().identifier().getStart();
        String declared = control.VAR() != null ? null
                : plainText(control.typeType()) + dims(control.variableDeclaratorId());
        String variable = hoist(name, declared);
        ExpressionContext iterable = control.expression();
        String source = expr(iterable);
        Optional<String> element = model.iterableElementType(iterable);
        int k = temps++;
        int condition = label();
        int end = label();
        if (element == null) {
            String array = field("$arr" + k, typeOf(iterable));
            String index = field("$i" + k, "int");
            line(array + " = " + source + ";");
            gen(index + " = 0;");
            begin(condition);
            gen("if (" + index + " >= " + array + ".length) { " + rawJump(end) + " }");
            gen(variable + " = " + array + "[" + index + "++];");
        } else {
            String type = element.map(e -> e.equals("java.lang.Object") ? "java.util.Iterator<?>"
                    : "java.util.Iterator<? extends " + e + ">").orElse("java.util.Iterator<?>");
            // An element type that cannot be written: the variable is kept as the nearest type that can, so cast to it.
            String next = element.isPresent() ? "" : "(" + hoistedTypes.get(model.declaration(name).id()) + ") ";
            String iterator = field("$it" + k, type);
            line(iterator + " = " + (SIMPLE.matcher(source).matches() ? source : "(" + source + ")")
                    + ".iterator();");
            begin(condition);
            gen("if (!" + iterator + ".hasNext()) { " + rawJump(end) + " }");
            gen(variable + " = " + next + iterator + ".next();");
        }
        loopBody(s, s.statement(0), end, condition);
        if (!terminated) {
            jump(condition);
        }
        begin(end);
    }

    /**
     * {@code for (await T x : source) body}: a subscriber (the local class {@code $Stream}) requests one item at a
     * time, and the loop resumes like an await when the item, or the end of the stream, has been signalled. The loop
     * is a lowered try-finally whose finally block cancels the subscription, unless the stream has ended.
     */
    private void awaitForStatement(StatementContext s, JavaAsyncParser.EnhancedForControlContext control) {
        Token name = control.variableDeclaratorId().identifier().getStart();
        String declared = control.VAR() != null ? null
                : plainText(control.typeType()) + dims(control.variableDeclaratorId());
        String variable = hoist(name, declared);
        ExpressionContext iterable = control.expression();
        String source = expr(iterable);
        Optional<String> element = model.iterableElementType(iterable);
        boolean exact = element != null && element.isPresent();
        String itemType = exact ? element.get() : "java.lang.Object";
        // An element type that cannot be written: the variable is kept as the nearest type that can, so cast to it.
        String cast = exact ? "" : "(" + hoistedTypes.get(model.declaration(name).id()) + ") ";
        declareStreamClass(control.getStart().getLine());
        usesHandlers = true;
        int k = temps++;
        String stream = field("$s" + k, "$Stream<" + itemType + ">");
        line(stream + " = new $Stream<" + itemType + ">($frame.$step);");
        Region outer = region;
        FinallyScope fin = newFinally();
        scopes.add(fin);
        region = new Region(throwToFinally(fin));
        int subscribed = label();
        int next = label();
        int item = label();
        int leave = label();
        int line = control.getStart().getLine();
        begin(label());
        line("java.util.concurrent.Flow.Publisher<" + (exact ? "? extends " + itemType : "?") + "> $pub = " + source
                + ";");
        gen("$frame.$state = " + subscribed + "; // for await, line " + line);
        gen("if (" + stream + ".subscribe($pub)) {\n"
                + INDENT + "continue $machine; // subscribed already: run the next state now\n"
                + "}");
        gen("return; // suspended: onSubscribe runs the next state");
        terminated = true;
        begin(subscribed);
        cancelCheck();
        begin(next);
        gen("$frame.$state = " + item + "; // request the next item");
        gen("if (" + stream + ".request()) {\n"
                + INDENT + "continue $machine; // signalled already: run the next state now\n"
                + "}");
        gen("return; // suspended: the signal runs the next state");
        terminated = true;
        begin(item);
        cancelCheck();
        gen("if (!" + stream + ".poll()) { " + rawJump(leave) + " }");
        gen(variable + " = " + cast + stream + ".take();");
        loopBody(s, s.statement(0), leave, next);
        if (!terminated) {
            jump(next);
        }
        begin(leave);
        exitNormally(fin, -1);
        region = outer;
        scopes.remove(fin);
        begin(fin.entry());
        gen(stream + ".close();");
        completePending(fin);
        begin(label());
    }

    /**
     * With {@code async(cancellable)}, a resumed body whose result was cancelled stops; so does a resumed stream
     * body whose subscription was cancelled.
     */
    private void cancelCheck() {
        if (stream) {
            // a stop ends the body like 'return;': catch clauses of the body cannot swallow it, finally blocks run
            gen("if ($out.stopped()) {\n"
                    + INDENT + returnCode(null, "\n" + INDENT) + "\n"
                    + "}");
        } else if (method.cancellable()) {
            gen("if ($result.isCancelled()) {\n"
                    + INDENT + "throw new java.util.concurrent.CancellationException();\n"
                    + "}");
        }
    }

    private boolean streamClassDeclared;

    /** The subscriber of the loops {@code for (await ...)}, declared once in front of the frame. */
    private void declareStreamClass(int line) {
        if (streamClassDeclared) {
            return;
        }
        streamClassDeclared = true;
        String i = bodyIndentation();
        String[] lines = {
                "/** The subscriber of a 'for (await ...)' loop: one item is requested at a time. */",
                "final class $Stream<T> implements java.util.concurrent.Flow.Subscriber<T> {",
                "    private final java.lang.Runnable step;",
                "    private final java.util.concurrent.atomic.AtomicBoolean want = new java.util.concurrent.atomic.AtomicBoolean();",
                "    private final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();",
                "    private volatile java.util.concurrent.atomic.AtomicBoolean gate = new java.util.concurrent.atomic.AtomicBoolean();",
                "    private volatile java.util.concurrent.Flow.Subscription subscription;",
                "    private volatile T item;",
                "    private volatile boolean has;",
                "    private volatile int end; // 1: onComplete, 2: onError",
                "    private volatile java.lang.Throwable error;",
                "    private volatile boolean violation;",
                "",
                "    $Stream(java.lang.Runnable step) {",
                "        this.step = step;",
                "    }",
                "",
                "    /** Subscribes and waits for onSubscribe; true if it is signalled already. */",
                "    boolean subscribe(java.util.concurrent.Flow.Publisher<? extends T> publisher) {",
                "        java.util.concurrent.atomic.AtomicBoolean g = arm();",
                "        publisher.subscribe(this);",
                "        return !g.compareAndSet(false, true);",
                "    }",
                "",
                "    /** Requests the next item and waits for a signal; true if it is signalled already. */",
                "    boolean request() {",
                "        if (violation) {",
                "            throw new java.lang.IllegalStateException(\"The publisher signalled without a request\");",
                "        }",
                "        java.util.concurrent.atomic.AtomicBoolean g = arm();",
                "        if (end != 0) {",
                "            wake();",
                "        } else {",
                "            subscription.request(1);",
                "        }",
                "        return !g.compareAndSet(false, true);",
                "    }",
                "",
                "    /** After a signal: true if there is an item, false at the end; throws the error of the stream. */",
                "    boolean poll() throws java.lang.Throwable {",
                "        if (has) {",
                "            return true;",
                "        }",
                "        if (violation) {",
                "            throw new java.lang.IllegalStateException(\"The publisher signalled without a request\");",
                "        }",
                "        if (end == 2) {",
                "            java.lang.Throwable e = error;",
                "            if (e instanceof java.util.concurrent.CompletionException && e.getCause() != null) {",
                "                e = e.getCause();",
                "            }",
                "            throw e;",
                "        }",
                "        return false;",
                "    }",
                "",
                "    T take() {",
                "        T value = item;",
                "        item = null;",
                "        has = false;",
                "        return value;",
                "    }",
                "",
                "    /** Leaves the loop: cancels the subscription, once, unless the stream has ended. */",
                "    void close() {",
                "        if (done.compareAndSet(false, true)) {",
                "            java.util.concurrent.Flow.Subscription s = subscription;",
                "            if (s != null) {",
                "                s.cancel();",
                "            }",
                "        }",
                "    }",
                "",
                "    @java.lang.Override",
                "    public void onSubscribe(java.util.concurrent.Flow.Subscription s) {",
                "        java.util.Objects.requireNonNull(s);",
                "        if (subscription != null || done.get()) {",
                "            s.cancel();",
                "            return;",
                "        }",
                "        subscription = s;",
                "        wake();",
                "    }",
                "",
                "    @java.lang.Override",
                "    public void onNext(T value) {",
                "        if (done.get()) {",
                "            return;",
                "        }",
                "        if (value == null) {",
                "            finish(2, new java.lang.NullPointerException(\"onNext(null)\"), true);",
                "        } else if (subscription == null || !want.compareAndSet(true, false)) {",
                "            // a signal that was not requested: a violation of the protocol, reported to the loop",
                "            if (done.compareAndSet(false, true)) {",
                "                violation = true;",
                "                java.util.concurrent.Flow.Subscription s = subscription;",
                "                if (s != null) {",
                "                    s.cancel();",
                "                }",
                "                wake();",
                "            }",
                "        } else {",
                "            item = value;",
                "            has = true;",
                "            resume();",
                "        }",
                "    }",
                "",
                "    @java.lang.Override",
                "    public void onError(java.lang.Throwable t) {",
                "        finish(2, t != null ? t : new java.lang.NullPointerException(\"onError(null)\"), false);",
                "    }",
                "",
                "    @java.lang.Override",
                "    public void onComplete() {",
                "        finish(1, null, false);",
                "    }",
                "",
                "    private void finish(int kind, java.lang.Throwable t, boolean cancel) {",
                "        if (done.compareAndSet(false, true)) {",
                "            error = t;",
                "            end = kind;",
                "            java.util.concurrent.Flow.Subscription s = subscription;",
                "            if (cancel && s != null) {",
                "                s.cancel();",
                "            }",
                "            wake();",
                "        }",
                "    }",
                "",
                "    private java.util.concurrent.atomic.AtomicBoolean arm() {",
                "        java.util.concurrent.atomic.AtomicBoolean g = new java.util.concurrent.atomic.AtomicBoolean();",
                "        gate = g;",
                "        want.set(true);",
                "        return g;",
                "    }",
                "",
                "    /** Resumes the machine if it waits for a signal: whichever of the two sides comes second runs it. */",
                "    private void wake() {",
                "        if (want.compareAndSet(true, false)) {",
                "            resume();",
                "        }",
                "    }",
                "",
                "    private void resume() {",
                "        if (!gate.compareAndSet(false, true)) {",
                "            step.run();",
                "        }",
                "    }",
                "}"};
        StringBuilder sb = new StringBuilder();
        for (int n = 0; n < lines.length; n++) {
            sb.append(n == 0 ? "" : "\n").append(lines[n].isEmpty() || n == 0 ? "" : i).append(lines[n]);
        }
        constantLines.add(line);
        constantDeclarations.add(sb.toString());
    }

    private String itemField;

    /**
     * {@code yield return e;}: the item is passed to the subscriber if it has requested one, else the body waits for
     * a request. The next state checks for a cancel, so that the finally blocks of the body run.
     */
    private void yieldReturnStatement(JavaAsyncParser.YieldReturnContext y) {
        if (itemField == null) {
            itemField = field("$item", itemType);
        }
        line(itemField + " = " + expr(y.expression()) + ";");
        int resume = label();
        gen("$frame.$state = " + resume + "; // yield return, line " + y.getStart().getLine());
        gen("if ($out.emit(" + itemField + ")) {\n"
                + INDENT + "continue $machine; // requested already: run the next state now\n"
                + "}");
        gen("return; // suspended: a request runs the next state");
        terminated = true;
        begin(resume);
        gen(itemField + " = null;");
        cancelCheck();
    }

    /** The indentation of the lines in the body of the generated method: one deeper for a stream. */
    private String bodyIndentation() {
        return baseIndentation() + (stream ? INDENT + INDENT : INDENT);
    }

    private boolean emitterClassDeclared;

    /** The subscription of a stream method, declared once in front of the frame. */
    private void declareEmitterClass(int line) {
        if (emitterClassDeclared) {
            return;
        }
        emitterClassDeclared = true;
        String i = bodyIndentation();
        String[] lines = {
                "/** The subscription of a stream: it holds the demand, and runs the body once there is some. */",
                "final class $Emitter<T> implements java.util.concurrent.Flow.Subscription {",
                "    private final java.util.concurrent.Flow.Subscriber<? super T> subscriber;",
                "    private final java.util.concurrent.atomic.AtomicLong demand = new java.util.concurrent.atomic.AtomicLong();",
                "    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();",
                "    private final java.util.concurrent.atomic.AtomicBoolean parked = new java.util.concurrent.atomic.AtomicBoolean();",
                "    private volatile boolean cancelled;",
                "    private volatile java.lang.Throwable invalid;",
                "    private volatile java.lang.Runnable step;",
                "    private T pending;",
                "",
                "    $Emitter(java.util.concurrent.Flow.Subscriber<? super T> subscriber) {",
                "        this.subscriber = subscriber;",
                "    }",
                "",
                "    /** Gives the subscription to the subscriber; the body starts with its first request. */",
                "    void open(java.lang.Runnable step) {",
                "        this.step = step;",
                "        subscriber.onSubscribe(this);",
                "    }",
                "",
                "    /** Whether the subscription was cancelled, or a request was not valid: the body must stop. */",
                "    boolean stopped() {",
                "        return cancelled || invalid != null;",
                "    }",
                "",
                "    @java.lang.Override",
                "    public void request(long n) {",
                "        if (n <= 0) {",
                "            fail(new java.lang.IllegalArgumentException(\"non-positive subscription request: \" + n"
                        + " + \" (Reactive Streams rule 3.9)\"));",
                "            return;",
                "        }",
                "        if (stopped()) {",
                "            return;",
                "        }",
                "        for (;;) {",
                "            long d = demand.get();",
                "            long sum = d + n;",
                "            if (demand.compareAndSet(d, sum < 0 ? java.lang.Long.MAX_VALUE : sum)) {",
                "                break;",
                "            }",
                "        }",
                "        if (started.compareAndSet(false, true)) {",
                "            step.run();",
                "        } else if (parked.compareAndSet(true, false)) {",
                "            resume();",
                "        }",
                "    }",
                "",
                "    @java.lang.Override",
                "    public void cancel() {",
                "        cancelled = true;",
                "        if (!started.compareAndSet(false, true) && parked.compareAndSet(true, false)) {",
                "            resume();",
                "        }",
                "    }",
                "",
                "    /** An invalid request ends the stream with an error, as a cancel stops the body. */",
                "    private void fail(java.lang.Throwable error) {",
                "        if (stopped()) {",
                "            return;",
                "        }",
                "        invalid = error;",
                "        if (started.compareAndSet(false, true)) {",
                "            end(null);",
                "        } else if (parked.compareAndSet(true, false)) {",
                "            resume();",
                "        }",
                "    }",
                "",
                "    /** The body passes an item: true if it goes on, false if it waits for a request. */",
                "    boolean emit(T item) {",
                "        java.util.Objects.requireNonNull(item, \"yield return of null (Reactive Streams rule 2.13)\");",
                "        if (stopped()) {",
                "            return true;",
                "        }",
                "        if (takeDemand()) {",
                "            next(item);",
                "            return true;",
                "        }",
                "        pending = item;",
                "        parked.set(true);",
                "        if ((demand.get() > 0 || stopped()) && parked.compareAndSet(true, false)) {",
                "            return release();",
                "        }",
                "        return false;",
                "    }",
                "",
                "    /** Called by the one that took the item out of the park: passes it on if there is demand. */",
                "    private boolean release() {",
                "        for (;;) {",
                "            if (stopped()) {",
                "                pending = null;",
                "                return true;",
                "            }",
                "            if (takeDemand()) {",
                "                T item = pending;",
                "                pending = null;",
                "                next(item);",
                "                return true;",
                "            }",
                "            // the demand was used by the body already: wait for the next request",
                "            parked.set(true);",
                "            if (demand.get() == 0 && !stopped() || !parked.compareAndSet(true, false)) {",
                "                return false;",
                "            }",
                "        }",
                "    }",
                "",
                "    private void resume() {",
                "        boolean go;",
                "        try {",
                "            go = release();",
                "        } catch (java.lang.Throwable thrown) {",
                "            go = true; // the subscriber threw: it is cancelled, and the body stops",
                "        }",
                "        if (go) {",
                "            step.run();",
                "        }",
                "    }",
                "",
                "    private boolean takeDemand() {",
                "        for (;;) {",
                "            long d = demand.get();",
                "            if (d == 0) {",
                "                return false;",
                "            }",
                "            if (d == java.lang.Long.MAX_VALUE || demand.compareAndSet(d, d - 1)) {",
                "                return true;",
                "            }",
                "        }",
                "    }",
                "",
                "    private void next(T item) {",
                "        try {",
                "            subscriber.onNext(item);",
                "        } catch (java.lang.Throwable thrown) {",
                "            cancelled = true; // a subscriber must not throw: its subscription is cancelled, the body stops",
                "        }",
                "    }",
                "",
                "    /** The body has ended: the only signal after the items, none after a cancel. */",
                "    void end(java.lang.Throwable error) {",
                "        if (cancelled) {",
                "            return;",
                "        }",
                "        try {",
                "            java.lang.Throwable bad = invalid;",
                "            if (bad != null) {",
                "                subscriber.onError(bad);",
                "            } else if (error != null) {",
                "                subscriber.onError(error);",
                "            } else {",
                "                subscriber.onComplete();",
                "            }",
                "        } catch (java.lang.Throwable ignored) {",
                "            // a subscriber must not throw",
                "        }",
                "    }",
                "}"};
        StringBuilder sb = new StringBuilder();
        for (int n = 0; n < lines.length; n++) {
            sb.append(n == 0 ? "" : "\n").append(lines[n].isEmpty() || n == 0 ? "" : i).append(lines[n]);
        }
        constantLines.add(line);
        constantDeclarations.add(sb.toString());
    }

    private void loopBody(StatementContext loop, StatementContext body, int breakLabel, int continueLabel) {
        scopes.add(new JumpScope(loop, breakLabel, continueLabel));
        statement(body);
        scopes.remove(scopes.size() - 1);
    }

    private void labeledStatement(StatementContext s) {
        int end = label();
        scopes.add(new JumpScope(s, end, -1));
        statement(s.statement(0));
        scopes.remove(scopes.size() - 1);
        begin(end);
    }

    // switch statements and expressions

    /** One {@code case} of a switch, or the labels of one group of an old-style switch. */
    private static final class Entry {
        final int target;
        final List<ExpressionContext> constants = new ArrayList<>();
        final List<String> enumNames = new ArrayList<>();
        /** A {@code PatternContext}, or the {@code SwitchLabelContext} of an old-style {@code case T v:}. */
        final List<ParserRuleContext> patterns = new ArrayList<>();
        ExpressionContext guard;
        boolean hasNull;
        boolean isDefault;

        Entry(int target) {
            this.target = target;
        }

        /** Pattern and null labels make a switch exhaustive and are tested in order, not by a Java switch. */
        boolean enhanced() {
            return hasNull || !patterns.isEmpty();
        }
    }

    private static boolean isNullLiteral(ExpressionContext e) {
        return e instanceof JavaAsyncParser.PrimaryExpressionContext p && p.primary().literal() != null
                && p.primary().literal().NULL_LITERAL() != null;
    }

    private static Entry entry(List<JavaAsyncParser.SwitchLabelContext> labels, int target) {
        Entry e = new Entry(target);
        for (JavaAsyncParser.SwitchLabelContext l : labels) {
            if (l.DEFAULT() != null) {
                e.isDefault = true;
            } else if (l.varName != null) {
                e.patterns.add(l);
            } else if (l.constantExpression != null) {
                if (isNullLiteral(l.constantExpression)) {
                    e.hasNull = true;
                } else {
                    e.constants.add(l.constantExpression);
                }
            } else if (l.enumConstantName != null) {
                e.enumNames.add(l.enumConstantName.getText());
            }
        }
        return e;
    }

    private static Entry entry(JavaAsyncParser.SwitchLabeledRuleContext r, int target) {
        Entry e = new Entry(target);
        if (r.CASE() == null) {
            e.isDefault = true;
        } else if (r.NULL_LITERAL() != null) {
            e.hasNull = true;
            e.isDefault = r.DEFAULT() != null;
        } else if (!r.casePattern().isEmpty()) {
            for (JavaAsyncParser.CasePatternContext p : r.casePattern()) {
                e.patterns.add(p.pattern());
            }
            e.guard = r.guard() == null ? null : r.guard().expression();
        } else if (r.expressionList() != null) {
            for (ExpressionContext x : r.expressionList().expression()) {
                if (isNullLiteral(x)) {
                    e.hasNull = true;
                } else {
                    e.constants.add(x);
                }
            }
        }
        return e;
    }

    private void switchStatement(StatementContext s) {
        String selector = expr(s.expression(0));
        int end = label();
        List<JavaAsyncParser.SwitchBlockStatementGroupContext> groups = s.switchBlockStatementGroup();
        List<Integer> groupLabels = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        for (JavaAsyncParser.SwitchBlockStatementGroupContext g : groups) {
            int group = label();
            groupLabels.add(group);
            entries.add(entry(g.switchLabel(), group));
        }
        if (!s.switchLabel().isEmpty()) {
            entries.add(entry(s.switchLabel(), end));
        }
        if (entries.stream().anyMatch(Entry::enhanced)) {
            chainDispatch(s.expression(0), selector, entries);
        } else {
            StringBuilder dispatch = new StringBuilder("switch (" + selector + ") {\n");
            for (int i = 0; i < groups.size(); i++) {
                for (JavaAsyncParser.SwitchLabelContext l : groups.get(i).switchLabel()) {
                    dispatch.append(INDENT).append(render(l)).append(":\n");
                }
                dispatch.append(INDENT).append(INDENT).append(rawJump(groupLabels.get(i))).append('\n');
            }
            if (!s.switchLabel().isEmpty()) {
                for (JavaAsyncParser.SwitchLabelContext l : s.switchLabel()) {
                    dispatch.append(INDENT).append(render(l)).append(":\n");
                }
                dispatch.append(INDENT).append(INDENT).append(rawJump(end)).append('\n');
            }
            dispatch.append('}');
            gen(dispatch.toString());
            if (entries.stream().anyMatch(e -> e.isDefault)) {
                terminated = true;
            } else {
                jump(end);
            }
        }
        scopes.add(new JumpScope(s, end, -1));
        for (int i = 0; i < groups.size(); i++) {
            begin(groupLabels.get(i));
            blockStatements(groups.get(i).blockStatement());
        }
        scopes.remove(scopes.size() - 1);
        begin(end);
    }

    private void arrowSwitchStatement(StatementContext s, JavaAsyncParser.SwitchExpressionContext sw) {
        ruleSwitch(s, sw, null);
    }

    /** A switch expression with {@code await}: its value is kept in a temporary, which the lowered switch sets. */
    private String switchExpression(JavaAsyncParser.ExpressionSwitchContext e) {
        String temp = temp(e);
        ruleSwitch(e, e.switchExpression(), temp);
        return read(temp);
    }

    /**
     * The rules of a switch of the {@code case ... ->} or {@code case ...:} form, as a statement
     * ({@code temp == null}) or as an expression whose value is stored in {@code temp}.
     */
    private void ruleSwitch(ParserRuleContext owner, JavaAsyncParser.SwitchExpressionContext sw, String temp) {
        boolean isExpression = temp != null;
        String selector = expr(sw.expression());
        int end = label();
        List<JavaAsyncParser.SwitchLabeledRuleContext> rules = sw.switchLabeledRule();
        List<Integer> ruleLabels = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        for (JavaAsyncParser.SwitchLabeledRuleContext r : rules) {
            int rule = label();
            ruleLabels.add(rule);
            entries.add(entry(r, rule));
        }
        if (entries.stream().anyMatch(Entry::enhanced)) {
            chainDispatch(sw.expression(), selector, entries);
        } else if (isExpression) {
            // A Java switch picks the state, so that javac adds what an exhaustive switch without default throws.
            StringBuilder dispatch = new StringBuilder("$frame.$state = switch (" + selector + ") {\n");
            for (int i = 0; i < rules.size(); i++) {
                JavaAsyncParser.SwitchLabeledRuleContext r = rules.get(i);
                dispatch.append(INDENT).append(r.CASE() == null ? "default" : "case " + render(r.expressionList()))
                        .append(" -> ").append(ruleLabels.get(i)).append(";\n");
            }
            dispatch.append("};\ncontinue $machine;");
            gen(dispatch.toString());
            terminated = true;
        } else {
            StringBuilder dispatch = new StringBuilder("switch (" + selector + ") {\n");
            for (int i = 0; i < rules.size(); i++) {
                JavaAsyncParser.SwitchLabeledRuleContext r = rules.get(i);
                if (r.CASE() != null) {
                    dispatch.append(INDENT).append("case ").append(r.expressionList() == null ? ""
                            : render(r.expressionList())).append(":\n");
                } else {
                    dispatch.append(INDENT).append("default:\n");
                }
                dispatch.append(INDENT).append(INDENT).append(rawJump(ruleLabels.get(i))).append('\n');
            }
            dispatch.append('}');
            gen(dispatch.toString());
            if (entries.stream().anyMatch(e -> e.isDefault)) {
                terminated = true;
            } else {
                jump(end);
            }
        }
        scopes.add(isExpression ? new YieldScope(owner, temp, end) : new JumpScope(owner, end, -1));
        for (int i = 0; i < rules.size(); i++) {
            JavaAsyncParser.SwitchLabeledRuleContext r = rules.get(i);
            begin(ruleLabels.get(i));
            JavaAsyncParser.SwitchRuleOutcomeContext outcome = r.switchRuleOutcome();
            ExpressionContext value = isExpression ? armValue(r) : null;
            if (value != null) {
                int savedLine = sourceLine;
                int savedEndLine = sourceEndLine;
                sourceLine = r.getStart().getLine();
                sourceEndLine = r.getStop().getLine();
                try {
                    line(temp + " = " + expr(value) + ";");
                } finally {
                    sourceLine = savedLine;
                    sourceEndLine = savedEndLine;
                }
                jump(end);
                continue;
            }
            blockStatements(outcome.block() != null ? outcome.block().blockStatement() : outcome.blockStatement());
            if (r.ARROW() != null && !terminated) {
                jump(end);
            }
        }
        scopes.remove(scopes.size() - 1);
        begin(end);
    }

    /** The expression of a {@code case ... -> expression;} rule, whose value is the value of the switch expression. */
    private static ExpressionContext armValue(JavaAsyncParser.SwitchLabeledRuleContext r) {
        JavaAsyncParser.SwitchRuleOutcomeContext outcome = r.switchRuleOutcome();
        if (r.ARROW() == null || outcome.block() != null || outcome.blockStatement().size() != 1) {
            return null;
        }
        StatementContext st = outcome.blockStatement(0).statement();
        return st == null ? null : st.statementExpression;
    }

    /**
     * Tests the labels in order, on a copy of the selector: a Java switch cannot test a pattern whose guard or
     * selector contains an await, and only the tests of a pattern switch have to follow Java's rules for null and
     * for a selector that matches nothing.
     */
    private void chainDispatch(ExpressionContext selectorExpression, String selector, List<Entry> entries) {
        Optional<String> type = rhsType(selectorExpression);
        SemanticModel.Kept kept = type.isEmpty() ? keptOfValue(selectorExpression) : null;
        if (type.isEmpty() && kept == null) {
            notDenotable(selectorExpression.getStart(), "the type of the selector of this switch");
        }
        String selectorType = type.orElse(kept != null ? kept.type() : "java.lang.Object");
        String sel = field("$sel" + temps++, selectorType);
        line(sel + " = " + selector + ";");
        if (entries.stream().noneMatch(e -> e.hasNull)) {
            gen("java.util.Objects.requireNonNull(" + sel + ");");
        }
        // Null matches only case null: test it first, as a constant test on a boxed selector would unbox it.
        for (Entry e : entries) {
            if (e.hasNull) {
                line("if (" + sel + " == null) { " + rawJump(e.target) + " }");
                break;
            }
        }
        Entry fallback = null;
        for (Entry e : entries) {
            if (e.isDefault) {
                fallback = e;
                continue;
            }
            Map<Integer, String> bindings = new HashMap<>();
            String test = entryTest(sel, selectorType, e, bindings);
            if (test == null) {
                continue;
            }
            if (e.guard != null && containsAwait(e.guard)) {
                int next = label();
                line("if (!(" + test + ")) { " + rawJump(next) + " }");
                line("if (" + expr(e.guard) + ") { " + rawJump(e.target) + " }");
                begin(next);
                continue;
            }
            String condition = test;
            if (e.guard != null) {
                activeBindings.putAll(bindings);
                try {
                    condition = "(" + test + ") && (" + render(e.guard) + ")";
                } finally {
                    activeBindings.clear();
                }
            }
            line("if (" + condition + ") { " + rawJump(e.target) + " }");
        }
        if (fallback != null) {
            jump(fallback.target);
        } else {
            // A switch that tests patterns or null is exhaustive, so this is reached only if the classes changed.
            gen("throw new java.lang.MatchException(null, null);");
            terminated = true;
        }
    }

    private String entryTest(String sel, String selectorType, Entry e, Map<Integer, String> bindings) {
        List<String> tests = new ArrayList<>();
        for (ExpressionContext c : e.constants) {
            if (selectorType.equals("java.lang.String")) {
                tests.add("(" + render(c) + ").equals(" + sel + ")");
            } else if (isEnumName(c)) {
                tests.add(sel + " == " + selectorType + "." + c.getText());
            } else {
                tests.add(sel + " == (" + render(c) + ")");
            }
        }
        for (String n : e.enumNames) {
            tests.add(sel + " == " + selectorType + "." + n);
        }
        for (ParserRuleContext p : e.patterns) {
            tests.add(patternTest(sel, p, bindings));
        }
        if (tests.isEmpty()) {
            return null;
        }
        return tests.size() == 1 ? tests.get(0) : "(" + String.join(") || (", tests) + ")";
    }

    /** A bare name in a case label: an enum constant, not a variable or a constant of another kind. */
    private boolean isEnumName(ExpressionContext c) {
        return c instanceof JavaAsyncParser.PrimaryExpressionContext p && p.primary().identifier() != null
                && model.reference(p.primary().identifier().getStart()) == null && !model.isConstantName(c)
                && !model.isTypeName(c);
    }

    /**
     * {@code sel instanceof PATTERN} where each variable of the pattern is a local that is copied to the frame field
     * of the variable: the variables of a switch label live across the states of the case.
     */
    private String patternTest(String sel, ParserRuleContext pattern, Map<Integer, String> bindings) {
        List<Token> names = new ArrayList<>();
        int start;
        int stop;
        if (pattern instanceof JavaAsyncParser.SwitchLabelContext l) {
            if (!"_".equals(l.varName.getText())) {
                names.add(l.varName.getStart());
            }
            start = l.typeType().getStart().getTokenIndex();
            stop = l.varName.getStop().getTokenIndex();
        } else {
            collectBindingNames((JavaAsyncParser.PatternContext) pattern, names);
            start = pattern.getStart().getTokenIndex();
            stop = pattern.getStop().getTokenIndex();
        }
        Map<Integer, String> locals = new HashMap<>();
        StringBuilder checks = new StringBuilder();
        for (Token name : names) {
            String local = name.getText() + "$b" + snapshots++ + suffix;
            String field = hoist(name, null);
            Variable v = model.declaration(name);
            String type = hoistedTypes.get(v.id());
            locals.put(name.getTokenIndex(), local);
            bindings.put(v.id(), local);
            // A NaN is not equal to itself, so a floating-point component is not compared.
            boolean floating = "double".equals(type) || "float".equals(type);
            checks.append(" && ").append(floating ? "((" + field + " = " + local + ") == " + local + " || true)"
                    : "((" + field + " = " + local + ") == " + local + ")");
        }
        StringBuilder text = new StringBuilder();
        for (int i = start; i <= stop; i++) {
            text.append(locals.getOrDefault(i, tokenText(tokens.get(i))));
        }
        return "(" + sel + " instanceof " + text + checks + ")";
    }

    private static void collectBindingNames(JavaAsyncParser.PatternContext p, List<Token> names) {
        if (p.variableDeclarators() != null) {
            Token name = p.variableDeclarators().variableDeclarator(0).variableDeclaratorId().identifier().getStart();
            if (!"_".equals(name.getText())) {
                names.add(name);
            }
        }
        if (p.componentPatternList() != null) {
            for (JavaAsyncParser.ComponentPatternContext c : p.componentPatternList().componentPattern()) {
                if (c.pattern() != null) {
                    collectBindingNames(c.pattern(), names);
                } else if (!"_".equals(c.identifier().getText())) {
                    names.add(c.identifier().getStart());
                }
            }
        }
    }

    // yield and assert

    /** The switch expression that a {@code yield} leaves, or null. */
    private static ParserRuleContext yieldTarget(StatementContext y) {
        for (ParserRuleContext c = y.getParent(); c != null; c = c.getParent()) {
            if (c instanceof JavaAsyncParser.LambdaBodyContext || c instanceof JavaAsyncParser.ClassBodyContext) {
                return null;
            }
            if (c instanceof JavaAsyncParser.ExpressionSwitchContext sw && isSwitchExpression(sw)) {
                return sw;
            }
        }
        return null;
    }

    /** A switch in statement position, such as {@code switch (x) { case 1 -> f(); };}, is a statement. */
    private static boolean isSwitchExpression(JavaAsyncParser.ExpressionSwitchContext sw) {
        if (!(sw.getParent() instanceof StatementContext st) || st.statementExpression != sw) {
            return true;
        }
        return st.getParent() instanceof BlockStatementContext b
                && b.getParent() instanceof JavaAsyncParser.SwitchRuleOutcomeContext o
                && o.getParent() instanceof JavaAsyncParser.SwitchLabeledRuleContext r
                && r.ARROW() != null && o.block() == null && o.blockStatement().size() == 1
                && r.getParent() instanceof JavaAsyncParser.SwitchExpressionContext outer
                && outer.getParent() instanceof JavaAsyncParser.ExpressionSwitchContext e && isSwitchExpression(e);
    }

    private int yieldScopeIndex(ParserRuleContext target) {
        for (int i = scopes.size() - 1; i >= 0; i--) {
            if (scopes.get(i) instanceof YieldScope y && y.target() == target) {
                return i;
            }
        }
        throw new IllegalStateException("yield outside a lowered switch expression");
    }

    private List<FinallyScope> finalliesAbove(int index) {
        List<FinallyScope> crossed = new ArrayList<>();
        for (int k = scopes.size() - 1; k > index; k--) {
            if (scopes.get(k) instanceof FinallyScope f) {
                crossed.add(f);
            }
        }
        return crossed;
    }

    private void yieldStatement(StatementContext s) {
        int index = yieldScopeIndex(yieldTarget(s));
        YieldScope y = (YieldScope) scopes.get(index);
        line(y.temp() + " = " + expr(s.expression(0)) + ";");
        gen(routedJump(finalliesAbove(index), y.end()));
        terminated = true;
    }

    /** {@code yield} in copied code: sets the value of the lowered switch expression and leaves it. */
    private void registerYieldRewrites() {
        forEachStatementIn(method.body(), s -> {
            ParserRuleContext target = s.YIELD() == null ? null : yieldTarget(s);
            if (target != null && containsAwait(target)) {
                addReplacement(s, false, () -> {
                    int index = yieldScopeIndex(target);
                    YieldScope y = (YieldScope) scopes.get(index);
                    return "{ " + y.temp() + " = " + render(s.expression(0)) + "; "
                            + copiedJump(s, routedJump(finalliesAbove(index), y.end())) + " }";
                });
            }
        });
    }

    /**
     * {@code assert c : m;} evaluates {@code c} and {@code m} only if assertions are enabled for the class. That is
     * read with {@code assert flag = true;}, then the assertion is an {@code if}.
     */
    private void assertStatement(StatementContext s) {
        if (assertionsField == null) {
            assertionsField = field("$assertions", "boolean");
        }
        int end = label();
        gen(assertionsField + " = false;");
        gen("assert " + assertionsField + " = true;");
        gen("if (!" + assertionsField + ") { " + rawJump(end) + " }");
        line("if (" + expr(s.expression(0)) + ") { " + rawJump(end) + " }");
        String detail = s.expression().size() > 1 ? expr(s.expression(1)) : "";
        line("throw new java.lang.AssertionError(" + detail + ");");
        terminated = true;
        begin(end);
    }

    // try statements

    private void tryStatement(StatementContext s) {
        JavaAsyncParser.ResourceSpecificationContext resources = s.resourceSpecification();
        Runnable body = resources == null
                ? () -> blockStatements(s.block().blockStatement())
                : () -> resources(resources.resources().resource(), 0, s.block());
        if (s.catchClause().isEmpty() && s.finallyBlock() == null) {
            body.run();
        } else {
            tryCatchFinally(body, s.catchClause(), s.finallyBlock());
        }
    }

    private void tryCatchFinally(Runnable body, List<JavaAsyncParser.CatchClauseContext> catches,
                                 JavaAsyncParser.FinallyBlockContext finallyBlock) {
        usesHandlers = true;
        Region outer = region;
        int after = label();
        FinallyScope fin = null;
        int throwToFinally = -1;
        if (finallyBlock != null) {
            fin = newFinally();
            throwToFinally = throwToFinally(fin);
            scopes.add(fin);
        }
        Region catchRegion = fin != null ? new Region(throwToFinally) : outer;
        int dispatch = catches.isEmpty() ? -1 : label();
        region = new Region(catches.isEmpty() ? throwToFinally : dispatch);
        begin(label());
        body.run();
        exitNormally(fin, after);
        if (!catches.isEmpty()) {
            region = catchRegion;
            begin(dispatch);
            gen("java.lang.Throwable $x = $frame.$exception;");
            List<Integer> catchLabels = new ArrayList<>();
            for (JavaAsyncParser.CatchClauseContext c : catches) {
                int handler = label();
                catchLabels.add(handler);
                Token name = c.identifier().getStart();
                String field = hoist(name, null);
                String type = hoistedTypes.get(model.declaration(name).id());
                boolean any = type.equals("java.lang.Throwable");
                List<String> tests = new ArrayList<>();
                for (JavaAsyncParser.QualifiedNameContext q : c.catchType().qualifiedName()) {
                    tests.add("$x instanceof " + plainText(q));
                }
                gen("if (" + (any ? "true" : String.join(" || ", tests)) + ") { " + field + " = "
                        + (any ? "$x" : "(" + type + ") $x") + "; " + rawJump(handler) + " }");
            }
            gen("throw $x;");
            terminated = true;
            for (int i = 0; i < catches.size(); i++) {
                begin(catchLabels.get(i));
                blockStatements(catches.get(i).block().blockStatement());
                exitNormally(fin, after);
            }
        }
        region = outer;
        if (fin != null) {
            scopes.remove(fin);
            begin(fin.entry());
            blockStatements(finallyBlock.block().blockStatement());
            if (!terminated) {
                completePending(fin);
            }
        }
        begin(after);
    }

    /**
     * {@code try (R r = e; ...) B}: each resource is a lowered try-finally that closes it; an exception from
     * {@code close} is suppressed by the primary exception (JLS 14.20.3.1).
     */
    private void resources(List<JavaAsyncParser.ResourceContext> list, int i, JavaAsyncParser.BlockContext block) {
        if (i == list.size()) {
            blockStatements(block.blockStatement());
            return;
        }
        usesHandlers = true;
        JavaAsyncParser.ResourceContext r = list.get(i);
        String reference;
        if (r.qualifiedName() != null) {
            reference = render(r.qualifiedName());
        } else {
            Token name = r.VAR() != null ? r.identifier().getStart() : r.variableDeclaratorId().identifier().getStart();
            String declared = r.VAR() != null ? null
                    : plainText(r.classOrInterfaceType()) + dims(r.variableDeclaratorId());
            reference = hoist(name, declared);
            line(reference + " = " + expr(r.expression()) + ";");
        }
        Region outer = region;
        FinallyScope fin = newFinally();
        scopes.add(fin);
        region = new Region(throwToFinally(fin));
        begin(label());
        resources(list, i + 1, block);
        int after = label();
        exitNormally(fin, after);
        scopes.remove(fin);
        region = outer;
        begin(fin.entry());
        String kind = "$frame.$fin" + fin.k() + "$kind";
        gen("if (" + reference + " != null) {\n"
                + INDENT + "if (" + kind + " == 1) {\n"
                + INDENT + INDENT + "try {\n"
                + INDENT + INDENT + INDENT + reference + ".close();\n"
                + INDENT + INDENT + "} catch (java.lang.Throwable $s) {\n"
                + INDENT + INDENT + INDENT + "$frame.$fin" + fin.k() + "$ex.addSuppressed($s);\n"
                + INDENT + INDENT + "}\n"
                + INDENT + "} else {\n"
                + INDENT + INDENT + reference + ".close();\n"
                + INDENT + "}\n"
                + "}");
        completePending(fin);
        begin(after);
    }

    private FinallyScope newFinally() {
        int k = finallies++;
        field("$fin" + k + "$kind", "int");
        field("$fin" + k + "$target", "int");
        field("$fin" + k + "$ex", "java.lang.Throwable");
        return new FinallyScope(k, label());
    }

    /** The handler state that enters {@code fin} with a pending exception. */
    private int throwToFinally(FinallyScope fin) {
        return deferredState("$frame.$fin" + fin.k() + "$kind = 1;\n$frame.$fin" + fin.k()
                + "$ex = $frame.$exception;\n" + rawJump(fin.entry()));
    }

    private void exitNormally(FinallyScope fin, int after) {
        if (terminated) {
            return;
        }
        if (fin != null) {
            gen("$frame.$fin" + fin.k() + "$kind = 0;");
            jump(fin.entry());
        } else {
            jump(after);
        }
    }

    /** At the end of a finally: rethrow, or jump to the pending target, or fall through. */
    private void completePending(FinallyScope fin) {
        String prefix = "$frame.$fin" + fin.k();
        gen("if (" + prefix + "$kind == 1) { throw " + prefix + "$ex; }");
        gen("if (" + prefix + "$kind == 2) { $frame.$state = " + prefix + "$target; continue $machine; }");
    }

    // jumps

    /** The jump code to the break or continue target of {@code target}, or null if it is not a lowered statement. */
    private String jumpTo(ParserRuleContext target, boolean isBreak) {
        for (int i = scopes.size() - 1; i >= 0; i--) {
            if (scopes.get(i) instanceof JumpScope j && j.target() == target) {
                List<FinallyScope> crossed = new ArrayList<>();
                for (int k = scopes.size() - 1; k > i; k--) {
                    if (scopes.get(k) instanceof FinallyScope f) {
                        crossed.add(f);
                    }
                }
                return routedJump(crossed, isBreak ? j.breakLabel() : j.continueLabel());
            }
        }
        return null;
    }

    /** Jumps to {@code target} through the finally blocks {@code crossed}, innermost first. */
    private String routedJump(List<FinallyScope> crossed, int target) {
        if (crossed.isEmpty()) {
            return rawJump(target);
        }
        FinallyScope first = crossed.get(0);
        int next = crossed.size() == 1 ? target : trampoline(crossed.subList(1, crossed.size()), target);
        return "$frame.$fin" + first.k() + "$kind = 2; $frame.$fin" + first.k() + "$target = " + next + "; "
                + rawJump(first.entry());
    }

    private int trampoline(List<FinallyScope> crossed, int target) {
        String key = crossed.get(0).k() + ":" + target;
        Integer existing = trampolines.get(key);
        if (existing != null) {
            return existing;
        }
        int id = deferredState(routedJump(crossed, target));
        trampolines.put(key, id);
        return id;
    }

    /** The loop, switch or labeled statement a break or continue refers to. */
    private ParserRuleContext resolveTarget(StatementContext jump) {
        boolean isBreak = jump.BREAK() != null;
        String label = jump.identifier() == null ? null : jump.identifier().getText();
        for (ParserRuleContext c = jump.getParent(); c != null && c != method.body(); c = c.getParent()) {
            if (c instanceof JavaAsyncParser.LambdaBodyContext || c instanceof JavaAsyncParser.ClassBodyContext) {
                return null;
            }
            if (c instanceof StatementContext st) {
                if (label != null) {
                    if (st.identifierLabel != null && st.identifierLabel.getText().equals(label)) {
                        if (isBreak) {
                            return st;
                        }
                        StatementContext loop = st;
                        while (loop.identifierLabel != null) {
                            loop = loop.statement(0);
                        }
                        return loop;
                    }
                } else if (st.FOR() != null || st.WHILE() != null || st.DO() != null
                        || (isBreak && (st.SWITCH() != null || st.switchExpression() != null
                                || st.statementExpression instanceof JavaAsyncParser.ExpressionSwitchContext))) {
                    return st;
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Expressions

    /** Emits what must run before {@code e}'s value is available; returns code for that value. */
    private String expr(ExpressionContext e) {
        if (!containsAwait(e)) {
            return render(e);
        }
        if (e instanceof AwaitExpressionContext a) {
            return await(a, expr(a.expression()), null);
        }
        if (e instanceof JavaAsyncParser.AwaitOnExpressionContext on) {
            AwaitExpressionContext a = (AwaitExpressionContext) on.expression(0);
            String operand = expr(a.expression());
            ExpressionContext executor = on.expression(1);
            if (containsAwait(executor)) {
                // The executor is evaluated after the operand: keep the operand's value across its awaits.
                String temp = temp(a.expression());
                line(temp + " = " + operand + ";");
                operand = read(temp);
            }
            return await(a, operand, expr(executor));
        }
        if (e instanceof JavaAsyncParser.TernaryExpressionContext t) {
            return conditional(t);
        }
        if (e instanceof BinaryOperatorExpressionContext b && b.bop != null) {
            String op = b.bop.getText();
            if (op.equals("&&") || op.equals("||")) {
                return shortCircuit(b, op.equals("&&"));
            }
            if (ASSIGNMENT_OPERATORS.contains(op)) {
                return assignment(b, op);
            }
        }
        if (e instanceof JavaAsyncParser.ExpressionSwitchContext sw) {
            return switchExpression(sw);
        }
        return lowerOperands(e);
    }

    /**
     * Evaluates the operands of {@code node} left to right: each operand evaluated before the last one that
     * contains an await is spilled into a temporary, unless deferring it cannot be observed.
     */
    private String lowerOperands(ParserRuleContext node) {
        List<ExpressionContext> operands = new ArrayList<>();
        collectOperands(node, operands);
        int last = -1;
        for (int i = 0; i < operands.size(); i++) {
            if (containsAwait(operands.get(i))) {
                last = i;
            }
        }
        for (int i = 0; i <= last; i++) {
            ExpressionContext op = operands.get(i);
            String text = containsAwait(op) ? expr(op) : null;
            if (i < last && !(text != null ? SYNTHETIC.matcher(text).matches() : isTrivial(op))) {
                String temp = temp(op);
                line(temp + " = " + (text != null ? text : render(op)) + ";");
                replace(op, read(temp));
            } else if (text != null) {
                replace(op, text);
            }
        }
        return render(node);
    }

    /** Emits an await; {@code executor} is the code of the executor of an {@code on} clause, or null. */
    private String await(AwaitExpressionContext a, String operand, String executor) {
        int k = awaits++;
        Token at = a.AWAIT().getSymbol();
        Optional<String> type = model.awaitType(at);
        SemanticModel.Kept kept = model.awaitKept(at);
        if (type.isEmpty() && kept == null) {
            notDenotable(at, "the result of this await");
        }
        String t = type.orElse(kept != null ? kept.type() : "java.lang.Object");
        String result = field("$await" + k, t);
        if (type.isEmpty() && kept != null && kept.cast() != null) {
            tempCasts.put(result, kept.cast());
        }
        int resume = label();
        line("java.util.concurrent.CompletionStage<? extends " + t + "> $stage = " + operand + ";");
        if (executor != null) {
            line("java.util.concurrent.Executor $executor = " + executor + ";");
            gen("java.util.Objects.requireNonNull($executor, \"the executor of 'await ... on'\");");
            gen("java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();");
            gen("$frame.$state = " + resume + "; // await on an executor, line " + at.getLine());
            gen("$stage.whenComplete(($v, $e) -> {\n"
                    + INDENT + result + " = $v;\n"
                    + INDENT + "$frame.$error = $e;\n"
                    + INDENT + "try {\n"
                    + INDENT + INDENT + "$executor.execute($frame.$step);\n"
                    + INDENT + "} catch (java.lang.Throwable $rejected) {\n"
                    + INDENT + INDENT + "$frame.$error = $rejected;\n"
                    + INDENT + INDENT + "if (!$gate.compareAndSet(false, true)) {\n"
                    + INDENT + INDENT + INDENT + "$frame.$step.run();\n"
                    + INDENT + INDENT + "}\n"
                    + INDENT + "}\n"
                    + "});");
            gen("if (!$gate.compareAndSet(false, true)) {\n"
                    + INDENT + "continue $machine; // rejected while registering: run the next state now\n"
                    + "}");
            gen("return; // suspended: the executor runs the next state");
        } else {
            gen("java.util.concurrent.atomic.AtomicBoolean $gate = new java.util.concurrent.atomic.AtomicBoolean();");
            gen("$frame.$state = " + resume + "; // await, line " + at.getLine());
            gen("$stage.whenComplete(($v, $e) -> {\n"
                    + INDENT + result + " = $v;\n"
                    + INDENT + "$frame.$error = $e;\n"
                    + INDENT + "if (!$gate.compareAndSet(false, true)) {\n"
                    + INDENT + INDENT + "$frame.$step.run();\n"
                    + INDENT + "}\n"
                    + "});");
            gen("if (!$gate.compareAndSet(false, true)) {\n"
                    + INDENT + "continue $machine; // already complete: run the next state now\n"
                    + "}");
            gen("return; // suspended: the callback runs the next state");
        }
        terminated = true;
        begin(resume);
        cancelCheck();
        gen("if ($frame.$error != null) {\n"
                + INDENT + "java.lang.Throwable $error = $frame.$error;\n"
                + INDENT + "if ($error instanceof java.util.concurrent.CompletionException"
                + " && $error.getCause() != null) {\n"
                + INDENT + INDENT + "$error = $error.getCause();\n"
                + INDENT + "}\n"
                + INDENT + "throw $error;\n"
                + "}");
        return read(result);
    }

    private String conditional(JavaAsyncParser.TernaryExpressionContext t) {
        if (!containsAwait(t.expression(1)) && !containsAwait(t.expression(2))) {
            return lowerOperands(t);
        }
        String temp = temp(t);
        String condition = expr(t.expression(0));
        int otherwise = label();
        int end = label();
        line("if (!(" + condition + ")) { " + rawJump(otherwise) + " }");
        line(temp + " = " + expr(t.expression(1)) + ";");
        jump(end);
        begin(otherwise);
        line(temp + " = " + expr(t.expression(2)) + ";");
        begin(end);
        return read(temp);
    }

    private String shortCircuit(BinaryOperatorExpressionContext b, boolean and) {
        if (!containsAwait(b.expression(1))) {
            return lowerOperands(b);
        }
        String temp = field("$t" + temps++, "boolean");
        line(temp + " = " + expr(b.expression(0)) + ";");
        int end = label();
        gen("if (" + (and ? "!" : "") + temp + ") { " + rawJump(end) + " }");
        line(temp + " = " + expr(b.expression(1)) + ";");
        begin(end);
        return temp;
    }

    /**
     * The variable is located (array and index, or object) before the right operand is evaluated; a compound
     * assignment also reads the variable's value first (JLS 15.26).
     */
    private String assignment(BinaryOperatorExpressionContext b, String op) {
        ExpressionContext lhs = b.expression(0);
        ExpressionContext rhs = b.expression(1);
        boolean rhsAwait = containsAwait(rhs);
        List<ExpressionContext> location = locationOperands(lhs);
        int last = -1;
        for (int i = 0; i < location.size(); i++) {
            if (containsAwait(location.get(i))) {
                last = i;
            }
        }
        int spillBefore = rhsAwait ? location.size() : last;
        for (int i = 0; i < location.size() && (i <= last || rhsAwait); i++) {
            ExpressionContext operand = location.get(i);
            String text = containsAwait(operand) ? expr(operand) : null;
            if (i < spillBefore && !(text != null ? SYNTHETIC.matcher(text).matches() : isTrivial(operand))) {
                String temp = temp(operand);
                line(temp + " = " + (text != null ? text : render(operand)) + ";");
                replace(operand, read(temp));
            } else if (text != null) {
                replace(operand, text);
            }
        }
        if (!rhsAwait) {
            return render(b);
        }
        String target = render(lhs);
        String result;
        if (op.equals("=")) {
            result = target + " = " + expr(rhs);
        } else {
            String type = typeOf(lhs);
            String old = field("$t" + temps++, type);
            line(old + " = " + target + ";");
            String value = expr(rhs);
            String binary = op.substring(0, op.length() - 1);
            result = target + " = " + compoundCast(type, binary, rhsType(rhs)) + "(" + old + " " + binary + " ("
                    + value + "))";
        }
        result = b.getParent() instanceof ExpressionContext ? "(" + result + ")" : result;
        Variable assigned = op.equals("=") ? simpleAssignments.get(b) : null;
        return assigned != null && !isCaptured(b) && hoisted.containsKey(assigned.id())
                ? markCopy(b, assigned, result, String.valueOf(COPY_EARLY)) : result;
    }

    private static List<ExpressionContext> locationOperands(ExpressionContext lhs) {
        ExpressionContext x = lhs;
        while (x instanceof JavaAsyncParser.PrimaryExpressionContext p && p.primary().expression() != null) {
            x = p.primary().expression();
        }
        if (x instanceof JavaAsyncParser.SquareBracketExpressionContext s) {
            return List.of(s.expression(0), s.expression(1));
        }
        if (x instanceof JavaAsyncParser.MemberReferenceExpressionContext m && m.identifier() != null) {
            return List.of(m.expression());
        }
        return List.of();
    }

    /** How to keep the value of an expression, or of the await that it is, if its type cannot be written. */
    private SemanticModel.Kept keptOfValue(ExpressionContext e) {
        if (e instanceof JavaAsyncParser.AwaitOnExpressionContext on) {
            e = on.expression(0);
        }
        return e instanceof AwaitExpressionContext a ? model.awaitKept(a.AWAIT().getSymbol())
                : model.expressionKept(e);
    }

    private Optional<String> rhsType(ExpressionContext rhs) {
        if (rhs instanceof JavaAsyncParser.AwaitOnExpressionContext on) {
            rhs = on.expression(0);
        }
        if (rhs instanceof AwaitExpressionContext a) {
            return model.awaitType(a.AWAIT().getSymbol());
        }
        Optional<String> type = model.expressionType(rhs);
        return type == null ? Optional.empty() : type;
    }

    /** The cast of JLS 15.26.2, where it is not redundant: {@code E1 = (T) ((E1) op (E2))}. */
    private static String compoundCast(String type, String op, Optional<String> rhsType) {
        String p = PRIMITIVES.contains(type) ? type : UNBOXED.get(type);
        if (p == null) {
            return ""; // String or Object: '+' produces a String
        }
        String result;
        if (p.equals("boolean")) {
            result = "boolean";
        } else if (op.equals("<<") || op.equals(">>") || op.equals(">>>")) {
            result = promote(p, "int");
        } else {
            String r = rhsType.map(t -> PRIMITIVES.contains(t) ? t : UNBOXED.get(t)).orElse(null);
            if (r == null) {
                return "(" + p + ") ";
            }
            result = promote(p, r);
        }
        return result.equals(p) ? "" : "(" + p + ") ";
    }

    private static String promote(String a, String b) {
        for (String t : List.of("double", "float", "long")) {
            if (a.equals(t) || b.equals(t)) {
                return t;
            }
        }
        return "int";
    }

    /** Whether evaluating {@code e} later instead of now cannot be observed. */
    private boolean isTrivial(ExpressionContext e) {
        if (isConstantExpression(e)) {
            return true;
        }
        if (e instanceof JavaAsyncParser.PrimaryExpressionContext p) {
            JavaAsyncParser.PrimaryContext primary = p.primary();
            if (primary.literal() != null || primary.THIS() != null || primary.SUPER() != null
                    || primary.CLASS() != null) {
                return true;
            }
            if (primary.expression() != null) {
                return isTrivial(primary.expression());
            }
            if (primary.identifier() != null) {
                if (model.isTypeName(e)) {
                    return true;
                }
                Variable v = model.reference(primary.identifier().getStart());
                return v != null && !assignedVariables.contains(v.id());
            }
            return false;
        }
        if (e instanceof JavaAsyncParser.ExpressionLambdaContext) {
            return true;
        }
        if (e instanceof JavaAsyncParser.MethodReferenceExpressionContext m) {
            return m.expression() == null || model.isTypeName(m.expression()) || isThis(m.expression());
        }
        if (e instanceof JavaAsyncParser.MemberReferenceExpressionContext && model.isTypeName(e)) {
            return true;
        }
        if (e instanceof JavaAsyncParser.CastExpressionContext c) {
            return isLiteral(c.expression());
        }
        if (e instanceof JavaAsyncParser.UnaryOperatorExpressionContext u) {
            String op = u.prefix.getText();
            return !op.equals("++") && !op.equals("--") && isLiteral(u.expression());
        }
        return false;
    }

    /**
     * A constant expression (JLS 15.29) that cannot throw: spilling it to a temporary would lose the implicit
     * narrowing that constants allow ({@code byte b = 1 + 1}). Division and remainder may throw, so are excluded.
     */
    private boolean isConstantExpression(ExpressionContext e) {
        if (e instanceof JavaAsyncParser.PrimaryExpressionContext p) {
            JavaAsyncParser.PrimaryContext primary = p.primary();
            if (primary.literal() != null) {
                return primary.literal().NULL_LITERAL() == null;
            }
            if (primary.expression() != null) {
                return isConstantExpression(primary.expression());
            }
            return primary.identifier() != null && model.isConstantName(e);
        }
        if (e instanceof JavaAsyncParser.MemberReferenceExpressionContext m) {
            // TypeName.Identifier only: a primary before the '.' is evaluated (JLS 15.11.1).
            return m.identifier() != null && model.isTypeName(m.expression()) && model.isConstantName(e);
        }
        if (e instanceof JavaAsyncParser.CastExpressionContext c) {
            return c.typeType().size() == 1 && CONSTANT_TYPES.contains(plainText(c.typeType(0)))
                    && isConstantExpression(c.expression());
        }
        if (e instanceof JavaAsyncParser.UnaryOperatorExpressionContext u) {
            String op = u.prefix.getText();
            return !op.equals("++") && !op.equals("--") && isConstantExpression(u.expression());
        }
        if (e instanceof JavaAsyncParser.BinaryOperatorExpressionContext b) {
            String op = b.bop == null ? "<<" : b.bop.getText();
            boolean assignment = op.endsWith("=") && !op.equals("==") && !op.equals("!=") && !op.equals("<=")
                    && !op.equals(">=");
            return !assignment && !op.equals("/") && !op.equals("%")
                    && isConstantExpression(b.expression(0)) && isConstantExpression(b.expression(1));
        }
        if (e instanceof JavaAsyncParser.TernaryExpressionContext t) {
            return isConstantExpression(t.expression(0)) && isConstantExpression(t.expression(1))
                    && isConstantExpression(t.expression(2));
        }
        return false;
    }

    private static final Set<String> CONSTANT_TYPES = Set.of("boolean", "byte", "short", "char", "int", "long",
            "float", "double", "String", "java.lang.String");

    private static boolean isLiteral(ExpressionContext e) {
        return e instanceof JavaAsyncParser.PrimaryExpressionContext p && p.primary().literal() != null;
    }

    private static boolean isThis(ExpressionContext e) {
        return e instanceof JavaAsyncParser.PrimaryExpressionContext p && p.primary().THIS() != null;
    }

    private static void collectOperands(ParserRuleContext node, List<ExpressionContext> out) {
        if (node.children == null) {
            return;
        }
        for (ParseTree c : node.children) {
            if (c instanceof ExpressionContext e) {
                out.add(e);
            } else if (c instanceof JavaAsyncParser.LambdaExpressionContext
                    || c instanceof JavaAsyncParser.ClassBodyContext
                    || c instanceof JavaAsyncParser.SwitchExpressionContext
                    || c instanceof JavaAsyncParser.BlockContext
                    || c instanceof JavaAsyncParser.TypeTypeContext
                    || c instanceof JavaAsyncParser.AnnotationContext
                    || c instanceof JavaAsyncParser.PatternContext) {
                continue;
            } else if (c instanceof ParserRuleContext p) {
                collectOperands(p, out);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Variables and fields

    private List<String> hoistParameters() {
        List<String> names = new ArrayList<>();
        if (method.parameters() instanceof JavaAsyncParser.LambdaParametersContext lambdaParameters) {
            for (Token name : lambdaParameterNames(lambdaParameters)) {
                names.add(hoist(name, null).substring("$frame.".length()));
            }
            return names;
        }
        List<JavaAsyncParser.FormalParameterContext> parameters = new ArrayList<>();
        collectParameters(method.parameters(), parameters);
        for (JavaAsyncParser.FormalParameterContext p : parameters) {
            String type = plainText(p.typeType()) + (p.ELLIPSIS() != null ? "[]" : "") + dims(p.variableDeclaratorId());
            String field = hoist(p.variableDeclaratorId().identifier().getStart(), type);
            names.add(field.substring("$frame.".length()));
        }
        return names;
    }

    /** The names of the parameters of a lambda, with or without types; their types come from javac. */
    private static List<Token> lambdaParameterNames(JavaAsyncParser.LambdaParametersContext p) {
        List<Token> names = new ArrayList<>();
        if (p.formalParameterList() != null) {
            for (JavaAsyncParser.FormalParameterContext f : p.formalParameterList().formalParameter()) {
                names.add(f.variableDeclaratorId().identifier().getStart());
            }
        } else if (p.lambdaLVTIList() != null) {
            for (JavaAsyncParser.LambdaLVTIParameterContext f : p.lambdaLVTIList().lambdaLVTIParameter()) {
                names.add(f.identifier().getStart());
            }
        } else {
            for (JavaAsyncParser.IdentifierContext id : p.identifier()) {
                names.add(id.getStart());
            }
        }
        return names;
    }

    private static void collectParameters(ParseTree tree, List<JavaAsyncParser.FormalParameterContext> result) {
        if (tree instanceof JavaAsyncParser.FormalParameterContext p) {
            result.add(p);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectParameters(tree.getChild(i), result);
        }
    }

    /**
     * Makes the variable declared at {@code name} a frame field; {@code type} null means its javac type.
     * Returns the field access.
     */
    private String hoist(Token name, String type) {
        Variable v = model.declaration(name);
        if (v == null) {
            throw new IllegalStateException("No variable declared at line " + name.getLine() + ": " + name.getText());
        }
        String existing = hoisted.get(v.id());
        if (existing != null) {
            return "$frame." + existing;
        }
        String cast = null;
        if (type == null) {
            if (v.type().isPresent()) {
                type = v.type().get();
            } else if (v.kept() != null && !isUnreachableVariable(v)) {
                // Kept as the nearest type that can be written; an intersection type is cast back where it is read.
                type = v.kept().type();
                cast = v.kept().cast();
            } else {
                notDenotable(name, "the type of '" + v.name() + "'");
                type = "java.lang.Object";
            }
        }
        if (cast != null) {
            casts.put(v.id(), cast);
        }
        String fieldName = v.name();
        for (int n = 2; fieldNames.contains(fieldName); n++) {
            fieldName = v.name() + "$" + n;
        }
        fieldNames.add(fieldName);
        fields.add(type + " " + fieldName + ";");
        fieldLines.add(name.getLine());
        hoisted.put(v.id(), fieldName);
        hoistedTypes.put(v.id(), type);
        return "$frame." + fieldName;
    }

    private String field(String name, String type) {
        fieldNames.add(name);
        fields.add(type + " " + name + ";");
        fieldLines.add(mappedLine(0));
        return "$frame." + name;
    }

    private String temp(ExpressionContext e) {
        Kept kept = held(e);
        String access = field("$t" + temps++, kept.type());
        if (kept.cast() != null) {
            tempCasts.put(access, kept.cast());
        }
        return access;
    }

    /** The code that reads a temporary: cast back to the type it was kept as, if that is not its own. */
    private String read(String access) {
        String cast = tempCasts.get(access);
        return cast == null ? access : "((" + cast + ") " + access + ")";
    }

    private String typeOf(ExpressionContext e) {
        return held(e).type();
    }

    /** The type of the field that keeps the value of {@code e}, and the cast to read it with, if any. */
    private Kept held(ExpressionContext e) {
        Optional<String> type = model.expressionType(e);
        if (type != null && type.isPresent()) {
            return new Kept(type.get(), null);
        }
        SemanticModel.Kept kept = model.expressionKept(e);
        if (kept != null && !model.isUnreachableReceiver(e)) {
            return new Kept(kept.type(), kept.cast());
        }
        notDenotable(e.getStart(), "the value of '" + abbreviate(plainText(e)) + "', which must be kept across"
                + " an 'await',");
        return new Kept("java.lang.Object", null);
    }

    private record Kept(String type, String cast) {
    }

    private Map<Integer, Token> tokensByOffset;

    /** Whether a member that only the type of the variable has is used: a copy kept as another type has none. */
    private boolean isUnreachableVariable(Variable v) {
        if (tokensByOffset == null) {
            tokensByOffset = new HashMap<>();
            for (TerminalNode t : terminals.values()) {
                tokensByOffset.put(t.getSymbol().getStartIndex(), t.getSymbol());
            }
        }
        for (int offset : model.referenceOffsets(v)) {
            Token t = tokensByOffset.get(offset);
            if (t != null && model.isUnreachableReceiver(t)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a declaration or assignment of {@code v} is in tokens {@code from} (inclusive) to {@code to}. */
    private boolean isAssignedBetween(Variable v, int from, int to) {
        for (int i = from; i < to; i++) {
            Token t = tokens.get(i);
            Variable declared = t.getChannel() == Token.DEFAULT_CHANNEL ? model.declaration(t) : null;
            if (declared != null && declared.id() == v.id() || assignmentTokens.contains(i)
                    && model.reference(t) != null && model.reference(t).id() == v.id()) {
                return true;
            }
        }
        return false;
    }

    private void collectAssignedVariables() {
        for (TerminalNode t : terminals.values()) {
            Variable v = model.reference(t.getSymbol());
            if (v == null || !(t.getParent() instanceof JavaAsyncParser.IdentifierContext id)
                    || !(id.getParent() instanceof JavaAsyncParser.PrimaryContext primary)) {
                continue;
            }
            ParserRuleContext x = primary.getParent();
            while (x.getParent() instanceof JavaAsyncParser.PrimaryContext p
                    && p.getParent() instanceof JavaAsyncParser.PrimaryExpressionContext pe) {
                x = pe;
            }
            ParserRuleContext parent = x.getParent();
            boolean assigned = parent instanceof BinaryOperatorExpressionContext b && b.bop != null
                    && ASSIGNMENT_OPERATORS.contains(b.bop.getText()) && b.expression(0) == x
                    || parent instanceof JavaAsyncParser.PostIncrementDecrementOperatorExpressionContext
                    || parent instanceof JavaAsyncParser.UnaryOperatorExpressionContext u
                            && (u.prefix.getText().equals("++") || u.prefix.getText().equals("--"));
            if (assigned) {
                assignedVariables.add(v.id());
                assignmentTokens.add(t.getSymbol().getTokenIndex());
                if (parent instanceof BinaryOperatorExpressionContext b && b.bop.getText().equals("=")) {
                    simpleAssignments.put(b, v);
                }
            }
        }
    }

    /** return, and break or continue to a lowered statement, inside verbatim code become jumps. */
    private void registerJumpRewrites() {
        for (StatementContext r : method.returns()) {
            ExpressionContext value = r.expression().isEmpty() ? null : r.expression(0);
            addReplacement(r, false, () -> {
                String v = value == null ? null : render(value);
                if (copy == null || !crossesCleanup(r, copy.root)) {
                    return "{ " + returnCode(v, " ") + " }";
                }
                // The value is computed now; the result is completed after the cleanup code ran.
                if (v == null || voidResult) {
                    return copiedJump(r, returnCode(null, " "));
                }
                String slot = "$return" + copy.id + "_" + (copy.jumps.size() + 1);
                copy.slots.add(resultType + " " + slot + " = null;");
                return "{ " + slot + " = " + v + "; " + copiedJump(r, returnCode(slot, " ")) + " }";
            });
        }
        forEachStatementIn(method.body(), s -> {
            if (s.BREAK() != null || s.CONTINUE() != null) {
                addReplacement(s, false, () -> {
                    String code = jumpTo(resolveTarget(s), s.BREAK() != null);
                    return code == null ? null : copiedJump(s, code);
                });
            }
        });
    }

    /**
     * {@code e instanceof T x} outside lambdas becomes {@code (e instanceof T x$b && ($frame.x = x$b) == x$b)}, so
     * that {@code x} is a field like the other locals. The variables of a record pattern are each copied, in the
     * order of the pattern.
     */
    private void registerBindingHoists() {
        forEachNode(method.body(), node -> {
            if (!(node instanceof JavaAsyncParser.InstanceOfOperatorExpressionContext i) || i.pattern() == null
                    || isCaptured(node)) {
                return;
            }
            List<Token> names = new ArrayList<>();
            collectBindingNames(i.pattern(), names);
            names.removeIf(n -> model.declaration(n) == null);
            if (names.isEmpty()) {
                return;
            }
            Map<Token, String> fieldOf = new HashMap<>();
            for (Token name : names) {
                fieldOf.put(name, hoist(name, null));
            }
            int start = i.pattern().getStart().getTokenIndex();
            int stop = i.pattern().getStop().getTokenIndex();
            addReplacement(i, true, () -> {
                Map<Integer, String> locals = new HashMap<>();
                StringBuilder checks = new StringBuilder();
                for (Token name : names) {
                    String local = name.getText() + "$b" + snapshots++ + suffix;
                    Variable variable = model.declaration(name);
                    locals.put(name.getTokenIndex(), local);
                    if (renderRoot != null) {
                        renderRoot.bindings().put(variable.id(), local);
                    }
                    String type = hoistedTypes.get(variable.id());
                    String field = fieldOf.get(name);
                    // A NaN is not equal to itself, so a floating-point component is not compared.
                    boolean floating = "double".equals(type) || "float".equals(type);
                    String copy = field + " = " + local;
                    checks.append(floating ? " && ((" + copy + ") == " + local + " || true)"
                            : " && (" + copy + ") == " + local);
                }
                StringBuilder pattern = new StringBuilder();
                for (int k = start; k <= stop; k++) {
                    pattern.append(locals.getOrDefault(k, tokenText(tokens.get(k))));
                }
                return "(" + render(i.expression()) + " instanceof " + pattern + checks + ")";
            });
        });
    }

    /** Pattern bindings that stay local must be used only in the code fragment that declares them. */
    private void checkUnhoistedBindings() {
        Map<Integer, Integer> tokenAtOffset = new HashMap<>();
        for (TerminalNode t : terminals.values()) {
            tokenAtOffset.put(t.getSymbol().getStartIndex(), t.getSymbol().getTokenIndex());
        }
        for (Variable v : model.declaredVariables()) {
            Integer declaration = tokenAtOffset.get(v.declarationOffset());
            if (v.kind() != ElementKind.BINDING_VARIABLE || declaration == null || hoisted.containsKey(v.id())) {
                continue;
            }
            Integer fragment = renderedBy.get(declaration);
            for (int offset : model.referenceOffsets(v)) {
                Integer ref = tokenAtOffset.get(offset);
                if (ref != null && fragment != null && !fragment.equals(renderedBy.get(ref))) {
                    Token t = tokens.get(ref);
                    error(DiagnosticCode.PATTERN_BINDING_ACROSS_AWAIT, t, "pattern variable '" + v.name()
                            + "' is used across code that contains 'await'; assign it to a local variable");
                    break;
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Rendering source text

    private void replace(ParserRuleContext ctx, String text) {
        addReplacement(ctx, false, () -> text);
    }

    private void addReplacement(ParserRuleContext ctx, boolean self, Supplier<String> text) {
        replacements.computeIfAbsent(ctx.getStart().getTokenIndex(), k -> new ArrayList<>())
                .add(new Replacement(ctx.getStop().getTokenIndex(), self, text));
    }

    private String render(ParserRuleContext ctx) {
        return render(ctx.getStart().getTokenIndex(), ctx.getStop().getTokenIndex());
    }

    /** The source text of tokens start..stop with replacements and hoisted variables, including comments. */
    private String render(int start, int stop) {
        return render(start, stop, ++renders);
    }

    /**
     * Renders with the given id of the fragment: the tokens of one fragment are in one scope, so a pattern variable
     * declared in it may be used by all of them.
     */
    private String render(int start, int stop, int id) {
        Map<Integer, String> snapshotNames = new HashMap<>();
        StringBuilder sb = new StringBuilder();
        RenderRoot root = new RenderRoot(start, stop, sb, renderRoot);
        renderRoot = root;
        int savedId = renderId;
        renderId = id;
        try {
            renderTokens(start, stop, id, snapshotNames, sb, root);
        } finally {
            renderRoot = root.outer;
            renderId = savedId;
        }
        root.insertSnapshots();
        return root.outer == null ? root.resolveCopies(sb.toString()) : sb.toString();
    }

    private void renderTokens(int start, int stop, int id, Map<Integer, String> snapshotNames, StringBuilder sb,
                              RenderRoot root) {
        Map<Integer, String> savedNames = activeSnapshotNames;
        activeSnapshotNames = snapshotNames;
        try {
            renderTokenRange(start, stop, id, snapshotNames, sb, root);
        } finally {
            activeSnapshotNames = savedNames;
        }
    }

    private void renderTokenRange(int start, int stop, int id, Map<Integer, String> snapshotNames, StringBuilder sb,
                                  RenderRoot root) {
        boolean copyRender = this.copyRender; // the text of an assignment: its own replacement is suppressed
        this.copyRender = false;
        for (int i = start; i <= stop; ) {
            if (root != null) {
                root.starts.put(i, sb.length());
            }
            String replaced = null;
            int end = -1;
            List<Replacement> candidates = replacements.get(i);
            if (candidates != null) {
                Replacement best = null;
                for (Replacement r : candidates) {
                    boolean whole = i == start && r.stop() == stop && !copyRender;
                    if (suppressed.contains(r)) {
                        continue;
                    }
                    if (r.stop() <= stop && (!whole || r.self()) && (best == null || r.stop() > best.stop())) {
                        best = r;
                    }
                }
                if (best != null) {
                    replaced = best.text().get();
                    end = best.stop();
                }
            }
            if (replaced != null) {
                if (root != null && replaced.indexOf(COPY_OPEN) >= 0) {
                    java.util.regex.Matcher marks = COPY_MARK.matcher(replaced);
                    while (marks.find()) {
                        root.outermost().assigned.add(Integer.parseInt(marks.group(3)));
                    }
                }
                sb.append(replaced);
                i = end + 1;
            } else {
                Token t = tokens.get(i);
                renderedBy.put(i, id);
                String text = variableText(t, snapshotNames);
                if (localClassDepth > 0 && t.getType() == JavaAsyncLexer.WS && text.indexOf('\n') >= 0) {
                    text = markLines(text, t.getLine());
                }
                sb.append(text);
                end = i++;
            }
            if (root != null) {
                root.ends.put(end, sb.length());
            }
        }
    }

    /**
     * The outermost text being rendered. A lambda or anonymous class inside one of its statements reads a copy of
     * a hoisted variable declared just before that statement, so that the copy has the value the variable has when
     * the lambda is created, also when the code before it in the same text assigns the variable.
     */
    private final class RenderRoot {
        final int start;
        final int stop;
        final StringBuilder sb;
        final Map<Integer, Integer> starts = new HashMap<>();
        final Map<Integer, Integer> ends = new HashMap<>();
        final Map<ParserRuleContext, List<String>> snapshots = new LinkedHashMap<>();
        final Map<String, String> names = new HashMap<>();
        /** For the outermost text: the variables it assigns, and the copies that its lambdas read of them. */
        final Set<Integer> assigned = new HashSet<>();
        final Map<Integer, String> copies = new HashMap<>();
        /** The text that this one is rendered inside of, as the replacement of one of its tokens, or null. */
        final RenderRoot outer;
        /** Hoisted pattern bindings declared in this text: their local is in scope where the source uses them. */
        final Map<Integer, String> bindings;

        RenderRoot(int start, int stop, StringBuilder sb, RenderRoot outer) {
            this.start = start;
            this.stop = stop;
            this.sb = sb;
            this.outer = outer;
            this.bindings = outer == null ? new HashMap<>() : outer.bindings;
        }

        Map<Integer, String> bindings() {
            return bindings;
        }

        RenderRoot outermost() {
            return outer == null ? this : outer.outermost();
        }

        /** The copy's name, or null if no statement inside this text can hold its declaration. */
        String snapshot(TerminalNode node, Variable v, String field) {
            ParserRuleContext anchor = snapshotAnchor(node);
            if (anchor == null) {
                return null;
            }
            int first = anchor.getStart().getTokenIndex();
            int last = anchor.getStop().getTokenIndex();
            if (first < start || last > stop || first == start && last == stop || !starts.containsKey(first)
                    || isAssignedBetween(v, first, node.getSymbol().getTokenIndex())) {
                return null; // or the copy would be taken before the statement assigns the variable
            }
            return names.computeIfAbsent(first + ":" + v.id(), k -> {
                String name = v.name() + "$c" + StateMachineGenerator.this.snapshots++ + suffix;
                snapshots.computeIfAbsent(anchor, a -> new ArrayList<>())
                        .add("final " + hoistedTypes.get(v.id()) + " " + name + " = $frame." + field + ";");
                return name;
            });
        }

        /** Turns the marks of assignments into the copies that were asked for, and removes the others. */
        String resolveCopies(String text) {
            if (text.indexOf(COPY_OPEN) < 0) {
                return text;
            }
            java.util.regex.Matcher m = COPY_MARK.matcher(text);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String name = copies.get(Integer.parseInt(m.group(3)));
                if (name == null && !m.group(2).isEmpty()) {
                    // Kept: a lambda of a later render may ask for the copy.
                    m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(m.group()));
                    continue;
                }
                boolean paren = !m.group(4).isEmpty();
                String replacement = name == null ? ""
                        : m.group(1).charAt(0) == COPY_OPEN ? (paren ? "(" : "") + name + " = " : paren ? ")" : "";
                m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(replacement));
            }
            m.appendTail(out);
            return out.toString();
        }

        void insertSnapshots() {
            // Insert from the end, so that the recorded positions stay valid; an end before a start at one position.
            List<Object[]> inserts = new ArrayList<>();
            snapshots.forEach((anchor, declarations) -> {
                String indent = indentationOf(anchor.getStart());
                boolean block = needsBlock(anchor);
                String text = (block ? "{ " : "") + String.join(" ", declarations) + nl + indent
                        + (block ? INDENT : "");
                inserts.add(new Object[] {starts.get(anchor.getStart().getTokenIndex()), 1, text});
                if (block) {
                    inserts.add(new Object[] {ends.get(anchor.getStop().getTokenIndex()), 0, " }"});
                }
            });
            inserts.sort((a, b) -> a[0].equals(b[0]) ? Integer.compare((int) b[1], (int) a[1])
                    : Integer.compare((int) b[0], (int) a[0]));
            for (Object[] insert : inserts) {
                sb.insert((int) insert[0], (String) insert[2]);
            }
        }
    }

    /**
     * A lambda or anonymous class that captures a variable which the same text assigns before it (the variable is
     * effectively final, so that is the assignment of its value) reads a copy that the assignment itself takes: the
     * assignment {@code x = e} becomes {@code (x$c = $frame.x = e)}, with {@code final T x$c;} declared before the
     * statement. The copy is taken in evaluation order, and nothing around the lambda changes, so that its target type
     * and the overload it selects are as in the source. Each assignment of the variable gets the copy, as each
     * would in the source, so that {@code javac} checks the copy as it checks the variable. The assignments are
     * marked while the text is rendered; the marks of those that no lambda needs are removed after.
     */
    private void registerAssignmentCopies() {
        simpleAssignments.forEach((assignment, v) -> {
            if (!isCaptured(assignment)) {
                Replacement[] own = new Replacement[1];
                own[0] = new Replacement(assignment.getStop().getTokenIndex(), false,
                        () -> assignmentCopy(assignment, v, own[0]));
                replacements.computeIfAbsent(assignment.getStart().getTokenIndex(), k -> new ArrayList<>())
                        .add(own[0]);
            }
        });
    }

    private String assignmentCopy(BinaryOperatorExpressionContext assignment, Variable v, Replacement own) {
        // Whatever else replaces the assignment as a whole still does, in its place.
        suppressed.add(own);
        copyRender = true;
        String text;
        try {
            text = render(assignment.getStart().getTokenIndex(), assignment.getStop().getTokenIndex(), renderId);
        } finally {
            suppressed.remove(own);
            copyRender = false;
        }
        if (renderRoot == null || !hoisted.containsKey(v.id())) {
            return text;
        }
        renderRoot.outermost().assigned.add(v.id());
        if (text.startsWith(COPY_OPEN + "" + COPY_EARLY + v.id())) {
            return text; // the text of an assignment with an await was marked when it was generated
        }
        return markCopy(assignment, v, text, "");
    }

    /**
     * The text of the assignment between the marks that turn it into the copy, if a lambda after it asks for one.
     * The marks of an assignment that contains an await are made while the states are generated, before the text is
     * rendered: the text that holds them registers the variable when it is appended (see renderTokenRange).
     */
    private static String markCopy(BinaryOperatorExpressionContext assignment, Variable v, String text,
                                   String early) {
        String paren = isStatementExpression(assignment) ? "" : "p";
        return COPY_OPEN + early + v.id() + paren + COPY_CLOSE + text + COPY_END + early + v.id() + paren
                + COPY_CLOSE;
    }

    /** Whether the expression is a statement of its own, which cannot be parenthesized. */
    private static boolean isStatementExpression(ParserRuleContext e) {
        return e.getParent() instanceof StatementContext st && st.statementExpression == e
                || e.getParent() instanceof JavaAsyncParser.ExpressionListContext l
                && (l.getParent() instanceof JavaAsyncParser.ForInitContext
                || l.getParent() instanceof JavaAsyncParser.ForControlContext);
    }

    /**
     * The statement or local variable declaration, outside lambdas and class bodies, that contains the outermost
     * lambda or class body around {@code node}.
     */
    private ParserRuleContext snapshotAnchor(ParseTree node) {
        ParseTree boundary = null;
        for (ParseTree c = node.getParent(); c != null && c != method.body(); c = c.getParent()) {
            if (c instanceof JavaAsyncParser.LambdaBodyContext || c instanceof JavaAsyncParser.ClassBodyContext) {
                boundary = c;
            }
        }
        if (boundary == null) {
            return null;
        }
        for (ParseTree c = boundary.getParent(); c != null && c != method.body(); c = c.getParent()) {
            ParserRuleContext candidate = null;
            if (c instanceof JavaAsyncParser.LocalVariableDeclarationContext d
                    && d.getParent() instanceof BlockStatementContext b && isInBlock(b)) {
                candidate = d;
            } else if (c instanceof StatementContext st && !isLabeled(st)
                    && (!(st.getParent() instanceof BlockStatementContext b) || isInBlock(b))) {
                candidate = st;
            }
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isLabeled(StatementContext s) {
        return s.getParent() instanceof StatementContext p && p.identifierLabel != null;
    }

    /** Whether declarations can be put before the block statement: not a statement of a {@code case ->} rule. */
    private static boolean isInBlock(BlockStatementContext b) {
        return !(b.getParent() instanceof JavaAsyncParser.SwitchRuleOutcomeContext);
    }

    /** A statement that is not a block statement is wrapped in a block that declares the copies. */
    private static boolean needsBlock(ParserRuleContext anchor) {
        return !(anchor.getParent() instanceof BlockStatementContext);
    }

    /** The text of a token: a variable kept in the frame, as a type that can be written, is cast back to its own. */
    private String variableText(Token t, Map<Integer, String> snapshotNames) {
        String text = plainVariableText(t, snapshotNames);
        if (casts.isEmpty() || assignmentTokens.contains(t.getTokenIndex())) {
            return text;
        }
        Variable v = t.getChannel() == Token.DEFAULT_CHANNEL ? model.reference(t) : null;
        String cast = v == null || text.equals(t.getText()) ? null : casts.get(v.id());
        return cast == null ? text : "((" + cast + ") " + text + ")";
    }

    private String plainVariableText(Token t, Map<Integer, String> snapshotNames) {
        Variable v = t.getChannel() == Token.DEFAULT_CHANNEL ? model.reference(t) : null;
        if (parent != null && v != null && !declaredHere(v)) {
            // A variable of the body around this lambda: read as that body reads it where it captures it.
            return parent.variableText(t, parent.activeSnapshotNames);
        }
        String constant = v == null ? null : constants.get(v.id());
        if (constant != null) {
            return constant;
        }
        if (localClassDepth > 0 && v != null && classCaptures.containsKey(v.id())) {
            return classCaptures.get(v.id());
        }
        if (localClassDepth > 0 && v != null && v.kind() == ElementKind.PARAMETER) {
            return t.getText(); // the class is declared before the frame, where the parameter is still in scope
        }
        String field = v == null ? null : hoisted.get(v.id());
        if (field == null) {
            // The lines of a text block are its value: they are emitted as written, not re-indented.
            return t.getType() == JavaAsyncLexer.TEXT_BLOCK ? t.getText().replace("\n", "\n" + VERBATIM_LINE)
                    : tokenText(t);
        }
        TerminalNode node = terminals.get(t.getTokenIndex());
        if (node == null || !isCaptured(node)) {
            return "$frame." + field;
        }
        // A lambda or anonymous class captures the current value, as it would capture the local variable.
        String inner = renderRoot == null ? null : renderRoot.bindings.get(v.id());
        if (inner == null && renderRoot != null) {
            inner = activeBindings.get(v.id());
        }
        for (RenderRoot r = renderRoot; inner == null && r != null; r = r.outer) {
            inner = r.snapshot(node, v, field);
        }
        if (inner != null) {
            return inner;
        }
        // The copy below is taken before the code being rendered. When this code assigns the variable first, the
        // assignment takes the copy instead (see registerAssignmentCopies).
        if (renderRoot != null && renderRoot.outermost().assigned.contains(v.id())) {
            return renderRoot.outermost().copies.computeIfAbsent(v.id(), id -> {
                String name = v.name() + "$c" + snapshots++ + suffix;
                pendingSnapshots.add("final " + hoistedTypes.get(id) + " " + name + ";");
                return name;
            });
        }
        return snapshotNames.computeIfAbsent(v.id(), id -> {
            String name = v.name() + "$c" + snapshots++ + suffix;
            pendingSnapshots.add("final " + hoistedTypes.get(id) + " " + name + " = $frame." + field + ";");
            return name;
        });
    }

    /** Whether the variable is declared in this lambda, parameters included. */
    private boolean declaredHere(Variable v) {
        return v.declarationOffset() >= method.declaration().getStart().getStartIndex()
                && v.declarationOffset() <= method.declaration().getStop().getStopIndex();
    }

    /** Whether the node is inside a lambda or class body nested in the async method body. */
    private boolean isCaptured(ParseTree node) {
        for (ParseTree c = node.getParent(); c != null && c != method.body(); c = c.getParent()) {
            if (c instanceof JavaAsyncParser.LambdaBodyContext || c instanceof JavaAsyncParser.ClassBodyContext) {
                return true;
            }
        }
        return false;
    }

    private String plainText(ParserRuleContext ctx) {
        return plainText(ctx.getStart().getTokenIndex(), ctx.getStop().getTokenIndex());
    }

    private String plainText(int start, int stop) {
        StringBuilder sb = new StringBuilder();
        for (int i = start; i <= stop; i++) {
            sb.append(tokenText(tokens.get(i)));
        }
        return sb.toString();
    }

    private void collectTerminals(ParseTree tree) {
        if (tree instanceof TerminalNode t) {
            terminals.put(t.getSymbol().getTokenIndex(), t);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectTerminals(tree.getChild(i));
        }
    }

    /** Statements of the body, excluding those of lambdas and class bodies inside it. */
    private static void forEachStatementIn(ParseTree body, java.util.function.Consumer<StatementContext> action) {
        for (int i = 0; i < body.getChildCount(); i++) {
            forEachStatement(body.getChild(i), action);
        }
    }

    /** Statements of the method, excluding those of lambdas and class bodies. */
    private static void forEachStatement(ParseTree tree, java.util.function.Consumer<StatementContext> action) {
        if (tree instanceof JavaAsyncParser.LambdaBodyContext || tree instanceof JavaAsyncParser.ClassBodyContext) {
            return;
        }
        if (tree instanceof StatementContext s) {
            action.accept(s);
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            forEachStatement(tree.getChild(i), action);
        }
    }

    private static void forEachNode(ParseTree tree, java.util.function.Consumer<ParseTree> action) {
        action.accept(tree);
        for (int i = 0; i < tree.getChildCount(); i++) {
            forEachNode(tree.getChild(i), action);
        }
    }

    private boolean containsAwait(ParserRuleContext ctx) {
        int start = ctx.getStart().getTokenIndex();
        int stop = ctx.getStop().getTokenIndex();
        for (int[] r : awaitRanges) {
            if (r[0] >= start && r[1] <= stop) {
                return true;
            }
        }
        return false;
    }

    private Token firstAwait(ParserRuleContext ctx) {
        for (AwaitExpressionContext a : method.awaits()) {
            if (a.getStart().getTokenIndex() >= ctx.getStart().getTokenIndex()
                    && a.getStop().getTokenIndex() <= ctx.getStop().getTokenIndex()) {
                return a.AWAIT().getSymbol();
            }
        }
        return ctx.getStart();
    }

    // ---------------------------------------------------------------------------------------------------------
    // States and code emission

    private int label() {
        return labels++;
    }

    /** Starts state {@code label}; the current state, if it can still complete, jumps to it. */
    private void begin(int label) {
        if (current != null && !terminated && current.code.isEmpty()) {
            // No code yet: the current state starts here too, in the current region.
            current.ids.add(label);
            current.handler = region.handler();
            return;
        }
        if (current != null && !terminated) {
            jump(label);
        }
        current = new State(label, region.handler());
        states.add(current);
        terminated = false;
    }

    private int deferredState(String code) {
        State s = new State(label(), -1);
        for (String l : code.split("\n", -1)) {
            s.addLine(stateIndent + l, nl, mappedLine(0));
        }
        deferred.add(s);
        return s.ids.get(0);
    }

    private static String rawJump(int target) {
        return "$frame.$state = " + target + "; continue $machine;";
    }

    private void jump(int target) {
        gen(rawJump(target));
        terminated = true;
    }

    /** Emits code containing source text, whose continuation lines are indented as in the source. */
    private void line(String text) {
        emit(text, true);
    }

    /** Emits generated code, with relative indentation. */
    private void gen(String text) {
        emit(text, false);
    }

    private void emit(String text, boolean source) {
        if (terminated) {
            begin(label()); // unreachable code still needs a state
        }
        if (current.line < 0) {
            current.line = sourceLine;
        }
        for (String d : pendingSnapshots) {
            current.addLine(stateIndent + d, nl, mappedLine(0));
        }
        pendingSnapshots.clear();
        if (text.indexOf(COPY_OPEN) >= 0) {
            text = COPY_MARK.matcher(text).replaceAll(""); // no lambda of the same text asked for the copy
        }
        String[] lines = text.split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            int mapped = mappedLine(source ? i : 0);
            java.util.regex.Matcher mark = LINE_MARK.matcher(l);
            if (mark.find()) {
                mapped = Integer.parseInt(mark.group(1)); // a line of a nested lambda: it knows its source line
                l = mark.replaceAll("");
            }
            if (l.startsWith(VERBATIM_LINE)) {
                // A nested lambda keeps the marker, for the body that contains it.
                current.addLine(parent != null ? l : l.substring(VERBATIM_LINE.length()), nl, mapped);
                continue;
            }
            if (i > 0 && source) {
                l = l.startsWith(from) ? l.substring(from.length()) : l.stripLeading();
            }
            current.addLine(l.isBlank() ? "" : stateIndent + l, nl, mapped);
        }
    }

    /**
     * The source line for line {@code i} of an emitted text: the line of the statement being lowered, advanced for
     * the continuation lines of copied source text, never beyond the end of the statement.
     */
    private int mappedLine(int i) {
        if (sourceLine < 1) {
            return method.body().getStop().getLine();
        }
        return Math.min(sourceLine + i, Math.max(sourceLine, sourceEndLine));
    }

    private void appendLeadingComments(BlockStatementContext s) {
        List<Token> hidden = tokens.getHiddenTokensToLeft(s.getStart().getTokenIndex());
        if (hidden == null) {
            return;
        }
        for (Token t : hidden) {
            if (t.getType() == JavaAsyncLexer.COMMENT || t.getType() == JavaAsyncLexer.LINE_COMMENT) {
                line(t.getText().stripTrailing());
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Helpers

    private static String dims(JavaAsyncParser.VariableDeclaratorIdContext id) {
        return "[]".repeat(id.LBRACK().size());
    }

    private static String abbreviate(String s) {
        String oneLine = s.replaceAll("\\s+", " ");
        return oneLine.length() <= 40 ? oneLine : oneLine.substring(0, 37) + "...";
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

    private void notDenotable(Token at, String what) {
        error(DiagnosticCode.TYPE_NOT_DENOTABLE, at, what + " has a type that cannot be written in Java source"
                + " here (e.g. an anonymous class, or a class that is not accessible); declare it with an explicit"
                + " type");
    }

    private void unsupported(Token at, String what) {
        error(DiagnosticCode.AWAIT_UNSUPPORTED, at, what + " is not supported yet");
    }

    private void error(DiagnosticCode code, Token at, String message) {
        diagnostics.add(Diagnostic.error(code, unit.source().name(), at.getLine(), at.getCharPositionInLine() + 1,
                message));
    }
}

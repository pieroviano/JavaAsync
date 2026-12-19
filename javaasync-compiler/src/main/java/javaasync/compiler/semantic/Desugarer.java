package javaasync.compiler.semantic;

import java.util.List;
import java.util.Set;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.grammar.JavaAsyncParser;
import javaasync.grammar.JavaAsyncParserBase;
import org.antlr.v4.runtime.Token;

/**
 * Builds the plain-Java view of a JavaAsync file that javac attributes (language spec, section 10):
 * <ul>
 *   <li>{@code async} is removed;</li>
 *   <li>{@code await e} becomes {@code javaasync$.Await.await(e)}, and {@code await e on x} becomes
 *       {@code javaasync$.Await.await(e, x)}, typed {@code T} for a
 *       {@code CompletionStage<? extends T>} and declared to throw {@code Throwable};</li>
 *   <li>{@code return e;} becomes {@code return javaasync$.Await.result(e);}, which checks {@code e} against the
 *       result type; in a {@code Void} method {@code return;} becomes {@code return null;};</li>
 *   <li>the body is wrapped in {@code try ... catch (Throwable)}, so it may throw any exception without changing
 *       the method signature; a {@code Void} body is also followed by {@code return null;}.</li>
 * </ul>
 * The method signature is unchanged, so overriding and calls from other files are attributed as written.
 */
final class Desugarer {

    static final String HELPER_PACKAGE = "javaasync$";
    static final String HELPER_CLASS = HELPER_PACKAGE + ".Await";
    static final String HELPER_PATH = HELPER_PACKAGE + "/Await.java";
    private static final String HELPER_TEMPLATE = """
            package javaasync$;

            public final class Await {
                private Await() {
                }

                public static <T> T await(java.util.concurrent.CompletionStage<? extends T> stage) throws Throwable {
                    throw new UnsupportedOperationException();
                }

                public static <T> T await(java.util.concurrent.CompletionStage<? extends T> stage,
                                          java.util.concurrent.Executor executor) throws Throwable {
                    throw new UnsupportedOperationException();
                }

                public static <T> Iterable<T> each(java.util.concurrent.Flow.Publisher<? extends T> source) {
                    throw new UnsupportedOperationException();
                }

                public static NotAPublisher each(Object source) {
                    throw new UnsupportedOperationException();
                }

                public static final class NotAPublisher {
                    private NotAPublisher() {
                    }
                }

                public static <T> void emit(T item) {
                    throw new UnsupportedOperationException();
                }

                public static <T> java.util.concurrent.CompletableFuture<T> result(T value) {
                    throw new UnsupportedOperationException();
                }

                //DONE-PROBE

                public static <T> java.util.concurrent.Flow.Publisher<T> probeStream() {
                    throw new UnsupportedOperationException();
                }

                public interface Sink<T> {
                    void emit(T item);
                }

                public interface Body<T> {
                    void run(Sink<T> sink) throws Throwable;
                }

                public static <T> java.util.concurrent.Flow.Publisher<T> stream(Body<T> body) {
                    throw new UnsupportedOperationException();
                }
            }
            """;

    /**
     * The helper with {@code done()} and {@code probe()} that return a {@code CompletableFuture}: attribution as in
     * 0.4.0, which keeps generic and overloaded calls with async lambdas as they were.
     */
    static final String HELPER_SOURCE = HELPER_TEMPLATE.replace("//DONE-PROBE", """
            public static java.util.concurrent.CompletableFuture<Void> done() {
                        throw new UnsupportedOperationException();
                    }

                    public static <T> java.util.concurrent.CompletableFuture<T> probe() {
                        throw new UnsupportedOperationException();
                    }""");

    /**
     * The helper whose {@code done()} and {@code probe()} also fit a target that returns a {@code Flow.Publisher}: an
     * async lambda without a value, and without {@code yield return}, is then an empty stream. It is used when
     * attribution with {@link #HELPER_SOURCE} has errors, because an intersection result type changes how javac infers
     * a generic call and resolves an overloaded one.
     */
    static final String HELPER_SOURCE_STREAMS = HELPER_TEMPLATE.replace("//DONE-PROBE", """
            public static <R extends java.util.concurrent.CompletableFuture<Void>
                            & java.util.concurrent.Flow.Publisher<?>> R done() {
                        throw new UnsupportedOperationException();
                    }

                    public static <X, R extends java.util.concurrent.CompletableFuture<X>
                            & java.util.concurrent.Flow.Publisher<?>> R probe() {
                        throw new UnsupportedOperationException();
                    }""");

    /** What javac's message names when the source of a {@code for (await ...)} is not a publisher. */
    static final String NOT_A_PUBLISHER = "NotAPublisher";
    static final String FOR_AWAIT_MESSAGE = "the source of 'for (await ...)' must be a"
            + " java.util.concurrent.Flow.Publisher, or a type that implements it";

    private static final String CATCH_ALL =
            " catch (java.lang.Throwable javaasync$any) { throw new java.lang.Error(javaasync$any); }";

    private Desugarer() {
    }

    /** The desugared text of {@code unit}, with the mapping back to the original text. */
    static OffsetMap desugar(ParsedUnit unit, List<AsyncMethod> methods) {
        return desugar(unit, methods, Set.of());
    }

    /**
     * Like {@link #desugar(ParsedUnit, List)}, and the bodies of the {@code blanked} methods, which have errors, are
     * replaced by a body that is valid for any result type, so that the rest of the file can be analyzed.
     */
    static OffsetMap desugar(ParsedUnit unit, List<AsyncMethod> methods, Set<AsyncMethod> blanked) {
        return desugar(unit, methods, blanked, List.of());
    }

    /**
     * Like {@link #desugar(ParsedUnit, List, Set)}, and the {@code stubs}, ranges of the original text that are the
     * bodies of methods, are replaced by a body that is valid for any result type: for an analysis that needs the
     * declarations of a file but one method only.
     */
    static OffsetMap desugar(ParsedUnit unit, List<AsyncMethod> methods, Set<AsyncMethod> blanked,
                             List<javaasync.compiler.ide.Range> stubs) {
        return desugar(unit, methods, blanked, stubs, -1);
    }

    /**
     * Like {@link #desugar(ParsedUnit, List, Set, List)}; with a {@code probeDepth} of 0 or more, the body of each
     * async lambda with that many async lambdas around it is
     * replaced by a return of {@code Await.probe()}, which compiles for any target that returns a
     * {@code CompletableFuture} and for no other: it tells a wrong target type from an error in a body.
     */
    static OffsetMap desugar(ParsedUnit unit, List<AsyncMethod> methods, Set<AsyncMethod> blanked,
                             List<javaasync.compiler.ide.Range> stubs, int probeDepth) {
        boolean probe = probeDepth >= 0;
        OffsetMap map = new OffsetMap(unit.source().text());
        for (javaasync.compiler.ide.Range stub : stubs) {
            map.replace(stub.start(), stub.end(), "{ throw new java.lang.Error(); }");
        }
        // Inner bodies first: where their closing text and that of the body around them share an offset, theirs comes first.
        List<AsyncMethod> innerFirst = new java.util.ArrayList<>(methods);
        innerFirst.sort(java.util.Comparator.comparingInt((AsyncMethod b) -> b.declaration().getStart().getStartIndex())
                .reversed());
        for (AsyncMethod m : innerFirst) {
            if (insideBlanked(m, methods, blanked) || probe && lambdaDepth(m, methods) > probeDepth) {
                continue; // its text is replaced with that of the body around it
            }
            if (blanked.contains(m)) {
                for (Token t : m.asyncModifiers()) {
                    map.replace(t.getStartIndex(), m.modifierStop(t).getStopIndex() + 1, "");
                }
                if (m.hasBody() && m.bodyStop().getStopIndex() >= m.bodyStart().getStartIndex()
                        && m.declaration().getStop() != null) {
                    map.replace(m.bodyStart().getStartIndex(), m.bodyStop().getStopIndex() + 1,
                            "{ throw new java.lang.Error(); }");
                }
                continue;
            }
            for (Token t : m.asyncModifiers()) {
                map.replace(t.getStartIndex(), m.modifierStop(t).getStopIndex() + 1, "");
            }
            Token open = m.bodyStart();
            Token close = m.bodyStop();
            if (m.isLambda()) {
                if (probe && lambdaDepth(m, methods) == probeDepth) {
                    map.replace(open.getStartIndex(), close.getStopIndex() + 1,
                            "{ return " + HELPER_CLASS + (m.stream() ? ".probeStream(); }" : ".probe(); }"));
                } else if (m.stream()) {
                    desugarStreamLambda(map, m, open, close);
                } else {
                    desugarLambda(map, m, open, close);
                }
                continue;
            }
            if (m.voidResult()) {
                map.insert(open.getStartIndex(), "{ try { if (true) ");
                map.insert(close.getStopIndex() + 1, " }" + CATCH_ALL + " return null; }");
            } else {
                map.insert(open.getStartIndex(), "{ try ");
                map.insert(close.getStopIndex() + 1, CATCH_ALL + " }");
            }
            returnsAndAwaits(map, m, " null");
        }
        if (!probe) {
            misplacedYieldReturns(map, unit, methods, blanked, stubs);
        }
        return map;
    }

    /**
     * A {@code yield return} outside a stream method is an error of the validator. It is kept as a call whose
     * argument javac still attributes, so that it adds no errors of its own to those of the file.
     */
    private static void misplacedYieldReturns(OffsetMap map, ParsedUnit unit, List<AsyncMethod> methods,
                                              Set<AsyncMethod> blanked,
                                              List<javaasync.compiler.ide.Range> stubs) {
        java.util.Set<JavaAsyncParser.YieldReturnContext> placed =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        methods.forEach(m -> placed.addAll(m.yieldReturns()));
        List<JavaAsyncParser.YieldReturnContext> misplaced = new java.util.ArrayList<>();
        collectYieldReturns(unit.tree(), placed, misplaced);
        for (JavaAsyncParser.YieldReturnContext y : misplaced) {
            int at = y.getStart().getStartIndex();
            boolean replaced = stubs.stream().anyMatch(s -> s.start() <= at && at < s.end())
                    || blanked.stream().anyMatch(b -> b.hasBody() && b.bodyStart().getStartIndex() <= at
                            && at <= b.bodyStop().getStopIndex())
                    || methods.stream().anyMatch(b -> insideBlanked(b, methods, blanked) && b.hasBody()
                            && b.bodyStart().getStartIndex() <= at && at <= b.bodyStop().getStopIndex());
            if (replaced || y.expression() == null || y.expression().getStop() == null) {
                continue;
            }
            map.replace(at, y.RETURN().getSymbol().getStopIndex() + 1, HELPER_CLASS + ".emit(");
            map.insert(y.expression().getStop().getStopIndex() + 1, ")");
        }
    }

    private static void collectYieldReturns(org.antlr.v4.runtime.tree.ParseTree tree,
                                            java.util.Set<JavaAsyncParser.YieldReturnContext> placed,
                                            List<JavaAsyncParser.YieldReturnContext> out) {
        if (tree instanceof JavaAsyncParser.YieldReturnContext y && !placed.contains(y) && y.YIELD() != null
                && y.RETURN() != null) {
            out.add(y);
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectYieldReturns(tree.getChild(i), placed, out);
        }
    }

    /**
     * The body of an async lambda. Whether the result is {@code Void} is not known before javac attributes the
     * lambda, so a body that returns no value ends with {@code return Await.done()}, a {@code
     * CompletableFuture<Void>}: javac then rejects it where the target's result is not a {@code Void} future.
     */
    private static void desugarLambda(OffsetMap map, AsyncMethod m, Token open, Token close) {
        String end;
        if (m.expressionBody() != null) {
            map.insert(open.getStartIndex(), "{ try { return " + HELPER_CLASS + ".result(");
            end = "); }" + CATCH_ALL + " }";
        } else if (m.voidResult()) {
            map.insert(open.getStartIndex(), "{ try { if (true) ");
            end = " }" + CATCH_ALL + " return " + HELPER_CLASS + ".done(); }";
        } else {
            map.insert(open.getStartIndex(), "{ try ");
            end = CATCH_ALL + " }";
        }
        returnsAndAwaits(map, m, " " + HELPER_CLASS + ".done()");
        // After the awaits: an await that ends the expression body closes its call at the same offset.
        map.insert(close.getStopIndex() + 1, end);
    }

    /**
     * The body of an async lambda with a {@code yield return}: the items go to a sink whose item type javac infers from
     * the target of the lambda, as the type argument of the {@code Flow.Publisher} that the lambda returns.
     */
    private static void desugarStreamLambda(OffsetMap map, AsyncMethod m, Token open, Token close) {
        String sink = sinkName(m);
        map.insert(open.getStartIndex(), "{ return " + HELPER_CLASS + ".stream(" + sink + " -> { try ");
        returnsAndAwaits(map, m, "");
        map.insert(close.getStopIndex() + 1, CATCH_ALL + " }); }");
    }

    private static String sinkName(AsyncMethod m) {
        return "javaasync$sink" + m.declaration().getStart().getStartIndex();
    }

    private static void returnsAndAwaits(OffsetMap map, AsyncMethod m, String emptyReturn) {
        // Returns before awaits: 'return await f()' needs "result(" inserted before the await is replaced.
        for (JavaAsyncParser.StatementContext r : m.returns()) {
            if (r.expression().isEmpty()) {
                map.insert(r.getStop().getStartIndex(), emptyReturn);
            } else {
                JavaAsyncParser.ExpressionContext value = r.expression(0);
                map.insert(value.getStart().getStartIndex(), HELPER_CLASS + ".result(");
                map.insert(value.getStop().getStopIndex() + 1, ")");
            }
        }
        for (JavaAsyncParser.AwaitExpressionContext a : m.awaits()) {
            Token await = a.AWAIT().getSymbol();
            map.replace(await.getStartIndex(), await.getStopIndex() + 1, HELPER_CLASS + ".await(");
            var on = JavaAsyncParserBase.onClauseOf(a);
            if (on == null) {
                map.insert(a.expression().getStop().getStopIndex() + 1, ")");
            } else {
                Token onToken = on.ON().getSymbol();
                map.replace(onToken.getStartIndex(), onToken.getStopIndex() + 1, ",");
                map.insert(on.expression(1).getStop().getStopIndex() + 1, ")");
            }
        }
        // After the awaits: an await that ends the source closes its call at the same offset.
        for (JavaAsyncParser.EnhancedForControlContext loop : m.awaitLoops()) {
            Token await = loop.AWAIT().getSymbol();
            map.replace(await.getStartIndex(), await.getStopIndex() + 1, "");
            map.insert(loop.expression().getStart().getStartIndex(), HELPER_CLASS + ".each(");
            map.insert(loop.expression().getStop().getStopIndex() + 1, ")");
        }
        // The item type is written as the type argument, so javac checks the item against the method's T.
        for (JavaAsyncParser.YieldReturnContext y : m.yieldReturns()) {
            if (y.expression() == null || y.expression().getStop() == null) {
                continue; // a syntax error, reported by the parser
            }
            map.replace(y.YIELD().getSymbol().getStartIndex(), y.RETURN().getSymbol().getStopIndex() + 1,
                    m.isLambda() ? sinkName(m) + ".emit(" : HELPER_CLASS + ".<" + m.resultType() + ">emit(");
            map.insert(y.expression().getStop().getStopIndex() + 1, ")");
        }
    }

    /** Whether {@code m} is inside the body of an async body of {@code all} that is blanked. */
    static boolean insideBlanked(AsyncMethod m, List<AsyncMethod> all, Set<AsyncMethod> blanked) {
        for (AsyncMethod b = AsyncValidator.enclosingBody(m, all); b != null;
             b = AsyncValidator.enclosingBody(b, all)) {
            if (blanked.contains(b)) {
                return true;
            }
        }
        return false;
    }

    static int lambdaDepth(AsyncMethod m, List<AsyncMethod> all) {
        int depth = 0;
        for (AsyncMethod b = AsyncValidator.enclosingBody(m, all); b != null;
             b = AsyncValidator.enclosingBody(b, all)) {
            if (b.isLambda()) {
                depth++;
            }
        }
        return depth;
    }
}

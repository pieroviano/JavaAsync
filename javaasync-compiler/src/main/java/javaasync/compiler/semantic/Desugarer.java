package javaasync.compiler.semantic;

import java.util.List;
import java.util.Set;
import javaasync.compiler.analysis.AsyncMethod;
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
    static final String HELPER_SOURCE = """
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

                public static <T> java.util.concurrent.CompletableFuture<T> result(T value) {
                    throw new UnsupportedOperationException();
                }
            }
            """;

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
        OffsetMap map = new OffsetMap(unit.source().text());
        for (javaasync.compiler.ide.Range stub : stubs) {
            map.replace(stub.start(), stub.end(), "{ throw new java.lang.Error(); }");
        }
        for (AsyncMethod m : methods) {
            if (blanked.contains(m)) {
                for (Token t : m.asyncModifiers()) {
                    map.replace(t.getStartIndex(), t.getStopIndex() + 1, "");
                }
                Token open = m.body() == null ? null : m.body().getStart();
                Token close = m.body() == null ? null : m.body().getStop();
                if (m.body() != null && m.body().block() != null && open != null && close != null
                        && close.getStopIndex() >= open.getStartIndex()) {
                    map.replace(open.getStartIndex(), close.getStopIndex() + 1, "{ throw new java.lang.Error(); }");
                }
                continue;
            }
            for (Token t : m.asyncModifiers()) {
                map.replace(t.getStartIndex(), t.getStopIndex() + 1, "");
            }
            Token open = m.body().getStart();
            Token close = m.body().getStop();
            if (m.voidResult()) {
                map.insert(open.getStartIndex(), "{ try { if (true) ");
                map.insert(close.getStopIndex() + 1, " }" + CATCH_ALL + " return null; }");
            } else {
                map.insert(open.getStartIndex(), "{ try ");
                map.insert(close.getStopIndex() + 1, CATCH_ALL + " }");
            }
            // Returns before awaits: 'return await f()' needs "result(" inserted before the await is replaced.
            for (JavaAsyncParser.StatementContext r : m.returns()) {
                if (r.expression().isEmpty()) {
                    map.insert(r.getStop().getStartIndex(), " null");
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
        }
        return map;
    }
}

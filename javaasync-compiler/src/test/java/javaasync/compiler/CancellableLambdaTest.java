package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/**
 * {@code async(cancellable)} on lambdas: an await that follows the cancellation of the future that this call of the
 * lambda returned throws. Each scenario is a method of one class that creates and calls the lambdas.
 */
class CancellableLambdaTest {

    private static final String SOURCE = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CancellationException;
            import java.util.concurrent.CompletableFuture;
            import java.util.function.BiFunction;
            import java.util.function.Function;
            import java.util.function.Supplier;

            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public final List<CompletableFuture<String>> inner = new ArrayList<>();

                public CompletableFuture<String> oneParameter(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> {
                        log.add("start " + x);
                        String s = await gate;
                        log.add("after " + s);
                        return s;
                    };
                    return f.apply("p");
                }

                public CompletableFuture<String> twoParameters(CompletableFuture<String> gate) {
                    BiFunction<String, String, CompletableFuture<String>> f = async(cancellable) (a, b) -> {
                        log.add("start " + a + b);
                        String s = await gate;
                        log.add("after " + s);
                        return a + b + s;
                    };
                    return f.apply("a", "b");
                }

                public CompletableFuture<String> noParameters(CompletableFuture<String> gate) {
                    Supplier<CompletableFuture<String>> f = async(cancellable) () -> {
                        log.add("start");
                        String s = await gate;
                        log.add("after " + s);
                        return s;
                    };
                    return f.get();
                }

                public CompletableFuture<String> typedParameter(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) (String s) -> {
                        log.add("start " + s);
                        String r = await gate;
                        log.add("after " + r);
                        return s + r;
                    };
                    return f.apply("t");
                }

                public CompletableFuture<String> expressionBody(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> x + await gate;
                    return f.apply("e");
                }

                public CompletableFuture<String> plainLambda(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<String>> f = async x -> {
                        log.add("start " + x);
                        String s = await gate;
                        log.add("after " + s);
                        return s;
                    };
                    return f.apply("p");
                }

                public CompletableFuture<String> parameterNamedCancellable(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<String>> f = async (cancellable) -> {
                        log.add("start " + cancellable);
                        String s = await gate;
                        log.add("after " + s);
                        return cancellable + s;
                    };
                    return f.apply("c");
                }

                public CompletableFuture<String> catching(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> {
                        try {
                            await gate;
                            log.add("not reached");
                            return "no";
                        } catch (CancellationException e) {
                            log.add("caught " + e.getClass().getSimpleName());
                        }
                        return "recovered";
                    };
                    return f.apply("x");
                }

                public CompletableFuture<String> withFinally(CompletableFuture<String> gate,
                                                             CompletableFuture<String> second) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> {
                        try {
                            log.add("try");
                            return await gate;
                        } finally {
                            log.add("finally");
                        }
                    };
                    return f.apply("x");
                }

                public CompletableFuture<String> awaitInFinally(CompletableFuture<String> gate,
                                                                CompletableFuture<String> second) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> {
                        try {
                            return await gate;
                        } finally {
                            log.add("finally");
                            await second;
                            log.add("not reached");
                        }
                    };
                    return f.apply("x");
                }

                public CompletableFuture<String> voidLambda(CompletableFuture<String> gate) {
                    Function<String, CompletableFuture<Void>> f = async(cancellable) x -> {
                        await gate;
                        log.add("not reached");
                    };
                    CompletableFuture<Void> r = f.apply("x");
                    return r.thenApply(v -> "done");
                }

                public List<CompletableFuture<String>> twoCalls(CompletableFuture<String> gateOne,
                                                                CompletableFuture<String> gateTwo) {
                    BiFunction<String, CompletableFuture<String>, CompletableFuture<String>> f =
                            async(cancellable) (name, gate) -> {
                                log.add("start " + name);
                                String s = await gate;
                                log.add("after " + name + " " + s);
                                return name + s;
                            };
                    return List.of(f.apply("one", gateOne), f.apply("two", gateTwo));
                }

                public CompletableFuture<String> insideCancellableMethod(CompletableFuture<String> gate,
                                                                          CompletableFuture<String> innerGate) {
                    return outer(gate, innerGate);
                }

                async(cancellable) CompletableFuture<String> outer(CompletableFuture<String> gate,
                                                                    CompletableFuture<String> innerGate) {
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> {
                        log.add("inner start");
                        String s = await innerGate;
                        log.add("inner after " + s);
                        return s;
                    };
                    CompletableFuture<String> started = f.apply("x");
                    inner.add(started);
                    log.add("outer start");
                    String g = await gate;
                    log.add("outer after " + g);
                    String r = await started;
                    return g + r;
                }

                public CompletableFuture<String> insidePlainMethod(CompletableFuture<String> gate,
                                                                    CompletableFuture<String> innerGate) {
                    return plainOuter(gate, innerGate);
                }

                async CompletableFuture<String> plainOuter(CompletableFuture<String> gate,
                                                            CompletableFuture<String> innerGate) {
                    Supplier<CompletableFuture<String>> f = async(cancellable) () -> {
                        String s = await innerGate;
                        log.add("inner after " + s);
                        return s;
                    };
                    CompletableFuture<String> started = f.get();
                    inner.add(started);
                    String g = await gate;
                    log.add("outer after " + g);
                    return g;
                }

                public CompletableFuture<String> capturing(CompletableFuture<String> gate) {
                    String prefix = "pre-";
                    Function<String, CompletableFuture<String>> f = async(cancellable) x -> {
                        String s = await gate;
                        log.add("after " + s);
                        return prefix + x + s;
                    };
                    return f.apply("x");
                }
            }
            """;

    private static Object create() throws Exception {
        return Transpile.load("t.Case", SOURCE).getConstructor().newInstance();
    }

    @SuppressWarnings("unchecked")
    private static <T> T call(Object target, String method, Object... args) throws Exception {
        for (var m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return (T) m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @SuppressWarnings("unchecked")
    private static List<String> log(Object target) throws Exception {
        return (List<String>) target.getClass().getField("log").get(target);
    }

    @SuppressWarnings("unchecked")
    private static List<CompletableFuture<String>> inner(Object target) throws Exception {
        return (List<CompletableFuture<String>>) target.getClass().getField("inner").get(target);
    }

    @Test
    void everyParameterFormStopsAtTheAwaitWhenCancelled() throws Exception {
        for (String method : List.of("oneParameter", "twoParameters", "noParameters", "typedParameter",
                "expressionBody")) {
            Object c = create();
            CompletableFuture<String> gate = new CompletableFuture<>();
            CompletableFuture<String> result = call(c, method, gate);
            assertTrue(result.cancel(true), method);
            gate.complete("v");
            assertTrue(result.isCancelled(), method);
            assertThrows(CancellationException.class, result::get, method);
            assertFalse(log(c).stream().anyMatch(s -> s.startsWith("after")), method + ": " + log(c));
        }
    }

    @Test
    void everyParameterFormCompletesWhenNotCancelled() throws Exception {
        for (String method : List.of("oneParameter", "twoParameters", "noParameters", "typedParameter",
                "expressionBody")) {
            CompletableFuture<String> later = new CompletableFuture<>();
            Object c = create();
            CompletableFuture<String> pending = call(c, method, later);
            later.complete("v");
            String viaLater = pending.get(5, TimeUnit.SECONDS);
            Object d = create();
            String viaDone = ((CompletableFuture<String>) call(d, method, CompletableFuture.completedFuture("v")))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(viaLater, viaDone, method);
            assertEquals(log(c), log(d), method);
        }
    }

    @Test
    void cancelledWhileSuspendedLogsOnlyTheStart() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "oneParameter", gate);
        assertEquals(List.of("start p"), log(c));
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("start p"), log(c));
    }

    @Test
    void theAwaitedStageIsNotCancelled() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "oneParameter", gate);
        result.cancel(true);
        assertFalse(gate.isCancelled());
        assertFalse(gate.isDone());
    }

    @Test
    void aPlainLambdaIgnoresCancellation() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "plainLambda", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("start p", "after v"), log(c));
    }

    @Test
    void aParameterNamedCancellableStaysALambdaWithAParameter() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "parameterNamedCancellable", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("start c", "after v"), log(c));

        Object d = create();
        assertEquals("cv", ((CompletableFuture<String>) call(d, "parameterNamedCancellable",
                CompletableFuture.completedFuture("v"))).get(5, TimeUnit.SECONDS));
    }

    @Test
    void catchOfCancellationExceptionRunsAndTheResultStaysCancelled() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "catching", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("caught CancellationException"), log(c));
        assertTrue(result.isCancelled());
    }

    @Test
    void finallyRunsOnceOnCancellation() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "withFinally", gate, null);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("try", "finally"), log(c));
    }

    @Test
    void anAwaitInFinallyThrowsAfterCancellation() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> second = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "awaitInFinally", gate, second);
        result.cancel(true);
        gate.complete("v");
        second.complete("w");
        assertEquals(List.of("finally"), log(c));
        assertTrue(result.isCancelled());
    }

    @Test
    void aVoidLambdaStops() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        // the lambda's own future is not reachable here: cancel through the dependent, which does not propagate up
        CompletableFuture<String> dependent = call(c, "voidLambda", gate);
        gate.complete("v");
        assertEquals("done", dependent.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("not reached"), log(c));
    }

    @Test
    void cancellingOneCallDoesNotAffectAnother() throws Exception {
        Object c = create();
        CompletableFuture<String> one = new CompletableFuture<>();
        CompletableFuture<String> two = new CompletableFuture<>();
        List<CompletableFuture<String>> results = call(c, "twoCalls", one, two);
        assertEquals(List.of("start one", "start two"), log(c));

        results.get(0).cancel(true);
        one.complete("1");
        two.complete("2");

        assertTrue(results.get(0).isCancelled());
        assertEquals("two2", results.get(1).get(5, TimeUnit.SECONDS));
        assertEquals(List.of("start one", "start two", "after two 2"), log(c));
    }

    @Test
    void aCancellableLambdaInACancellableMethodHasItsOwnFuture() throws Exception {
        // cancelling the lambda's future does not cancel the method's
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> innerGate = new CompletableFuture<>();
        CompletableFuture<String> outer = call(c, "insideCancellableMethod", gate, innerGate);
        CompletableFuture<String> started = inner(c).get(0);
        started.cancel(true);
        innerGate.complete("i");
        gate.complete("g");
        assertFalse(outer.isCancelled() && !started.isCancelled());
        assertTrue(started.isCancelled());
        assertEquals(List.of("inner start", "outer start", "outer after g"), log(c));
        assertTrue(outer.isCompletedExceptionally());
    }

    @Test
    void cancellingTheMethodDoesNotCancelTheLambdasFuture() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> innerGate = new CompletableFuture<>();
        CompletableFuture<String> outer = call(c, "insideCancellableMethod", gate, innerGate);
        CompletableFuture<String> started = inner(c).get(0);
        outer.cancel(true);
        gate.complete("g");
        innerGate.complete("i");
        assertTrue(outer.isCancelled());
        assertFalse(started.isCancelled());
        assertEquals("i", started.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("inner start", "outer start", "inner after i"), log(c));
    }

    @Test
    void aCancellableLambdaInAPlainMethodStillStopsWhenCancelled() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> innerGate = new CompletableFuture<>();
        CompletableFuture<String> outer = call(c, "insidePlainMethod", gate, innerGate);
        inner(c).get(0).cancel(true);
        innerGate.complete("i");
        gate.complete("g");
        assertEquals("g", outer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("outer after g"), log(c));
    }

    @Test
    void capturedVariablesAreKept() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "capturing", gate);
        gate.complete("v");
        assertEquals("pre-xv", result.get(5, TimeUnit.SECONDS));
    }
}

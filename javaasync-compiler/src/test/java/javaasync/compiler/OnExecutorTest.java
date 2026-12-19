package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** {@code await e on x}: evaluation order, the thread of the continuation, and the failure modes of the executor. */
class OnExecutorTest {

    // ------------------------------------------------------------------------------------------------------
    // Equivalence with the synchronous reference (the executor does not change what is computed)

    private static final String HEADER = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Executor;
            import java.util.concurrent.TimeUnit;

            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;

                String t(String s) {
                    log.add(s);
                    return s;
                }

                Executor pool() {
                    log.add("pool");
                    return Runnable::run;
                }

                Executor nothing() {
                    log.add("nothing");
                    return null;
                }

                <T> CompletableFuture<T> v(T value) {
                    log.add("v:" + value);
                    return complete(value, null);
                }

                <T> CompletableFuture<T> fail(String message) {
                    log.add("fail:" + message);
                    return complete(null, new IllegalStateException(message));
                }

                private <T> CompletableFuture<T> complete(T value, Throwable error) {
                    CompletableFuture<T> f = new CompletableFuture<>();
                    Runnable c = () -> {
                        if (error == null) {
                            f.complete(value);
                        } else {
                            f.completeExceptionally(error);
                        }
                    };
                    if (delayed) {
                        CompletableFuture.delayedExecutor(1, TimeUnit.MILLISECONDS).execute(c);
                    } else {
                        c.run();
                    }
                    return f;
                }

            """;

    private static final Map<String, String> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String body) {
        SCENARIOS.put(name, body);
    }

    static {
        scenario("operandThenExecutorLeftToRight", """
                String s = t("a") + await v("b") on pool();
                return s + t("c");
                """);
        scenario("executorBindsAtUnaryPrecedence", """
                int n = await v(1) on pool() + 2;
                String s = "" + await v("x") on pool() + await v("y") on pool();
                return n + s;
                """);
        scenario("executorWithAwait", """
                return await v("a") on (await v(true) ? pool() : nothing());
                """);
        scenario("awaitInOperandAndExecutor", """
                return await v(await v("a")) on pool();
                """);
        scenario("failureIsUnwrappedAndCatchable", """
                String s = "";
                try {
                    await fail("boom") on pool();
                } catch (IllegalStateException e) {
                    s += e.getMessage();
                } finally {
                    s += "!";
                }
                return s;
                """);
        scenario("nullExecutorThrowsNullPointerException", """
                try {
                    return await v("a") on nothing();
                } catch (NullPointerException e) {
                    return "npe";
                }
                """);
        scenario("onClauseInLoopAndConditional", """
                String s = "";
                for (int i = 0; i < 3; i++) {
                    s += i % 2 == 0 ? await v("e") on pool() : await v("o");
                }
                return s;
                """);
        scenario("onAsVariableName", """
                int on = await v(2) on pool();
                String s = "" + on + on;
                return s + (await v(on) on pool());
                """);
    }

    private static Class<?> asyncClass;
    private static Class<?> referenceClass;

    private static String sourceText() {
        StringBuilder source = new StringBuilder(HEADER);
        SCENARIOS.forEach((name, body) -> {
            source.append("    public async CompletableFuture<String> ").append(name).append("() {\n");
            body.lines().forEach(l -> source.append("        ").append(l).append('\n'));
            source.append("    }\n\n");
        });
        return source.append("}\n").toString();
    }

    private static synchronized void compile() throws Exception {
        if (asyncClass != null) {
            return;
        }
        String text = sourceText();
        Class<?> async = Transpile.load("t.Case", text);
        referenceClass = JavacHarness.compile(Map.of("t/Case.java", EquivalenceTest.reference(text),
                "t/Ref.java", EquivalenceTest.REF)).loadClass("t.Case");
        asyncClass = async;
    }

    @TestFactory
    Stream<DynamicTest> scenariosBehaveLikeTheirSynchronousReference() {
        return SCENARIOS.keySet().stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            compile();
            String expected = EquivalenceTest.outcome(referenceClass, name, false);
            assertEquals(expected, EquivalenceTest.outcome(asyncClass, name, false), "already complete futures");
            assertEquals(expected, EquivalenceTest.outcome(asyncClass, name, true), "futures completed later");
        }));
    }

    @Test
    void referenceOutcomes() throws Exception {
        compile();
        assertEquals("[v:1, pool, v:x, pool, v:y, pool] => returned 3xy",
                EquivalenceTest.outcome(referenceClass, "executorBindsAtUnaryPrecedence", false));
        assertEquals("[v:a, nothing] => returned npe",
                EquivalenceTest.outcome(referenceClass, "nullExecutorThrowsNullPointerException", false));
    }

    // ------------------------------------------------------------------------------------------------------
    // Threads and executors

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> new Thread(r, "worker"));

    @AfterAll
    static void shutdown() {
        WORKER.shutdownNow();
    }

    private static final String THREADS = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Executor;

            public class Threads {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());

                String here() {
                    return Thread.currentThread().getName();
                }

                public async CompletableFuture<String> resume(CompletableFuture<String> f, Executor ex) {
                    log.add("before " + here());
                    String a = await f on ex;
                    log.add("after " + here());
                    String b = await f;
                    log.add("plain " + here());
                    return a + b;
                }

                public async CompletableFuture<String> twice(CompletableFuture<String> f, Executor ex) {
                    await f on ex;
                    await f on ex;
                    return here();
                }

                public async CompletableFuture<String> rejected(CompletableFuture<String> f, Executor ex) {
                    try {
                        await f on ex;
                        return "no";
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        return "rejected on " + here();
                    } finally {
                        log.add("finally");
                    }
                }

                public async CompletableFuture<String> nullExecutor(CompletableFuture<String> f) {
                    try {
                        await f on (Executor) null;
                        return "no";
                    } catch (NullPointerException e) {
                        return "npe";
                    }
                }

                public async CompletableFuture<String> failing(CompletableFuture<String> f, Executor ex) {
                    try {
                        await f on ex;
                        return "no";
                    } catch (IllegalStateException e) {
                        return e.getMessage() + " on " + here();
                    }
                }

                public async CompletableFuture<Integer> on(int on) {
                    int result = on + 1;
                    return await CompletableFuture.completedFuture(result) on Runnable::run;
                }
            }
            """;

    private static Object threads() throws Exception {
        return Transpile.load("t.Threads", THREADS).getConstructor().newInstance();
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

    private static CompletableFuture<String> later(String value) {
        CompletableFuture<String> f = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            f.complete(value);
        }, "completer");
        t.start();
        return f;
    }

    @Test
    void continuationRunsOnTheExecutorWhenTheStageIsComplete() throws Exception {
        Object s = threads();
        CompletableFuture<String> r = call(s, "resume", CompletableFuture.completedFuture("x"), WORKER);

        assertEquals("xx", r.get(5, TimeUnit.SECONDS));
        String main = Thread.currentThread().getName();
        // The code after 'on' runs on the worker even though the stage was complete; a plain await then continues
        // on the thread that is running the machine (the worker).
        assertEquals(List.of("before " + main, "after worker", "plain worker"), log(s));
    }

    @Test
    void continuationRunsOnTheExecutorWhenTheStageCompletesLater() throws Exception {
        Object s = threads();
        CompletableFuture<String> r = call(s, "resume", later("y"), WORKER);

        assertFalse(r.isDone());
        assertEquals("yy", r.get(5, TimeUnit.SECONDS));
        assertEquals("after worker", log(s).get(1));
    }

    @Test
    void everyOnAwaitCostsOneTask() throws Exception {
        Object s = threads();
        java.util.concurrent.atomic.AtomicInteger tasks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.Executor counting = r -> {
            tasks.incrementAndGet();
            WORKER.execute(r);
        };
        CompletableFuture<String> r = call(s, "twice", CompletableFuture.completedFuture("x"), counting);

        assertEquals("worker", r.get(5, TimeUnit.SECONDS));
        assertEquals(2, tasks.get());
    }

    @Test
    void rejectingExecutorResumesOnTheCompletingThreadAndThrowsAtTheAwait() throws Exception {
        java.util.concurrent.Executor rejecting = r -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        };
        Object s = threads();

        CompletableFuture<String> done = call(s, "rejected", CompletableFuture.completedFuture("x"), rejecting);
        assertEquals("rejected on " + Thread.currentThread().getName(), done.get(5, TimeUnit.SECONDS));

        CompletableFuture<String> pending = call(s, "rejected", later("y"), rejecting);
        assertEquals("rejected on completer", pending.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("finally", "finally"), log(s));
    }

    @Test
    void rejectionIsReportedThroughTheResultWhenNotCaught() throws Exception {
        Object s = Transpile.load("t.Plain", """
                package t;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Executor;

                public class Plain {
                    public async CompletableFuture<String> m(CompletableFuture<String> f, Executor ex) {
                        return await f on ex;
                    }
                }
                """).getConstructor().newInstance();
        java.util.concurrent.Executor rejecting = r -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        };

        CompletableFuture<String> r = call(s, "m", later("y"), rejecting);

        ExecutionException e = assertThrows(ExecutionException.class, () -> r.get(5, TimeUnit.SECONDS));
        assertInstanceOf(java.util.concurrent.RejectedExecutionException.class, e.getCause());
    }

    @Test
    void rejectionsInALoopRunInConstantStackDepth() throws Exception {
        Object s = Transpile.load("t.Loop", """
                package t;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Executor;
                import java.util.concurrent.RejectedExecutionException;

                public class Loop {
                    public async CompletableFuture<Integer> m(Executor ex, int n) {
                        int rejected = 0;
                        for (int i = 0; i < n; i++) {
                            try {
                                await CompletableFuture.completedFuture(1) on ex;
                            } catch (RejectedExecutionException e) {
                                rejected++;
                            }
                        }
                        return rejected;
                    }
                }
                """).getConstructor().newInstance();
        java.util.concurrent.Executor rejecting = r -> {
            throw new java.util.concurrent.RejectedExecutionException();
        };

        java.lang.reflect.Method m = s.getClass().getMethod("m", java.util.concurrent.Executor.class, int.class);
        @SuppressWarnings("unchecked")
        CompletableFuture<Integer> r = (CompletableFuture<Integer>) m.invoke(s, rejecting, 100_000);

        assertEquals(100_000, r.get(60, TimeUnit.SECONDS));
    }

    @Test
    void queuedExecutorRunsALoopInConstantStackDepth() throws Exception {
        Object s = Transpile.load("t.Queued", """
                package t;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Executor;

                public class Queued {
                    public async CompletableFuture<Integer> m(Executor ex, int n) {
                        int sum = 0;
                        for (int i = 0; i < n; i++) {
                            sum += await CompletableFuture.completedFuture(1) on ex;
                        }
                        return sum;
                    }
                }
                """).getConstructor().newInstance();
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            java.lang.reflect.Method m = s.getClass().getMethod("m", java.util.concurrent.Executor.class, int.class);
            @SuppressWarnings("unchecked")
            CompletableFuture<Integer> r = (CompletableFuture<Integer>) m.invoke(s, single, 100_000);
            assertEquals(100_000, r.get(60, TimeUnit.SECONDS));
        } finally {
            single.shutdownNow();
        }
    }

    @Test
    void nullExecutorThrowsBeforeRegistering() throws Exception {
        Object s = threads();
        CompletableFuture<String> never = new CompletableFuture<>();

        CompletableFuture<String> r = call(s, "nullExecutor", never);

        assertEquals("npe", r.get(5, TimeUnit.SECONDS));
    }

    @Test
    void failedStageIsUnwrappedAndRaisedOnTheExecutor() throws Exception {
        Object s = threads();
        CompletableFuture<String> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("boom"));

        CompletableFuture<String> r = call(s, "failing", failed, WORKER);

        assertEquals("boom on worker", r.get(5, TimeUnit.SECONDS));
    }

    @Test
    void onIsAnOrdinaryNameElsewhere() throws Exception {
        Object s = threads();
        CompletableFuture<Integer> r = call(s, "on", 4);
        assertEquals(5, r.get(5, TimeUnit.SECONDS));
    }

    @Test
    void generatedCodeUsesTheGateOnlyWhenTheExecutorRejects() {
        String java = Transpile.toJava(Map.of("T.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Executor;

                class T {
                    async CompletableFuture<String> m(CompletableFuture<String> f, Executor ex) {
                        return await f on ex;
                    }
                }
                """)).values().iterator().next();

        assertTrue(java.contains("$executor.execute($frame.$step)"));
        int rejection = java.indexOf("catch (java.lang.Throwable $rejected)");
        assertTrue(rejection > 0);
        assertTrue(java.indexOf("$gate.compareAndSet") > rejection, "the success path must not use the gate");
    }
}

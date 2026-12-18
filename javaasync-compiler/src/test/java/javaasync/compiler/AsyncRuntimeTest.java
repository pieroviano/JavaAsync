package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/** Generated async methods compile with javac and behave as the language specification says. */
class AsyncRuntimeTest {

    private static final String IMPORTS = """
            package t;

            import java.io.IOException;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            """;

    private static Object call(Object target, String method, Object... args) throws Exception {
        for (var m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, String name) throws Exception {
        return (T) target.getClass().getField(name).get(target);
    }

    private static Throwable failure(CompletableFuture<?> future) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        return e.getCause();
    }

    private static final String SEQUENCE = IMPORTS + """
            public class Sequence {
                public final List<String> log = new ArrayList<>();
                public final CompletableFuture<String> first = new CompletableFuture<>();
                public final CompletableFuture<Integer> second = new CompletableFuture<>();

                public async CompletableFuture<String> run(String prefix) {
                    log.add("start");
                    String a = await first;
                    log.add("after first: " + a + " on " + Thread.currentThread().getName());
                    int b = await second;
                    log.add("after second: " + b);
                    prefix = prefix + a; // reassigning a parameter is allowed
                    return prefix + b;
                }
            }
            """;

    @Test
    void awaitsSuspendWithoutBlockingAndResumeInOrder() throws Exception {
        Object s = Transpile.load("t.Sequence", SEQUENCE).getConstructor().newInstance();
        List<String> log = field(s, "log");

        CompletableFuture<?> result = (CompletableFuture<?>) call(s, "run", "p-");

        assertFalse(result.isDone());
        assertEquals(List.of("start"), log);

        CompletableFuture<String> first = field(s, "first");
        Thread completer = new Thread(() -> first.complete("x"), "completer");
        completer.start();
        completer.join();
        assertEquals(List.of("start", "after first: x on completer"), log);
        assertFalse(result.isDone());

        CompletableFuture<Integer> second = field(s, "second");
        second.complete(2);
        assertEquals("p-x2", result.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("start", "after first: x on completer", "after second: 2"), log);
    }

    @Test
    void completedStagesContinueSynchronously() throws Exception {
        Object s = Transpile.load("t.Sequence", SEQUENCE).getConstructor().newInstance();
        CompletableFuture<String> first = field(s, "first");
        CompletableFuture<Integer> second = field(s, "second");
        first.complete("y");
        second.complete(3);

        CompletableFuture<?> result = (CompletableFuture<?>) call(s, "run", "");

        assertTrue(result.isDone());
        assertEquals("y3", result.join());
        String thread = Thread.currentThread().getName();
        assertEquals(List.of("start", "after first: y on " + thread, "after second: 3"), field(s, "log"));
    }

    /** Completions race with callback registration: each step must still run exactly once. */
    @Test
    void racingCompletionsResumeExactlyOnce() throws Exception {
        Object adder = Transpile.load("t.Adder", IMPORTS + """
                import java.util.concurrent.atomic.AtomicInteger;

                public class Adder {
                    public final AtomicInteger resumed = new AtomicInteger();

                    public async CompletableFuture<Integer> add(CompletableFuture<Integer> a,
                                                                CompletableFuture<Integer> b) {
                        int x = await a;
                        int y = await b;
                        resumed.incrementAndGet();
                        return x + y;
                    }
                }
                """).getConstructor().newInstance();
        int n = 2000;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<CompletableFuture<?>> results = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                CompletableFuture<Integer> a = new CompletableFuture<>();
                CompletableFuture<Integer> b = new CompletableFuture<>();
                int value = i;
                pool.execute(() -> a.complete(value));
                pool.execute(() -> b.complete(1));
                results.add((CompletableFuture<?>) call(adder, "add", a, b));
            }
            long sum = 0;
            for (CompletableFuture<?> r : results) {
                sum += (Integer) r.get(10, TimeUnit.SECONDS);
            }
            assertEquals((long) n * (n - 1) / 2 + n, sum);
            java.util.concurrent.atomic.AtomicInteger resumed = field(adder, "resumed");
            assertEquals(n, resumed.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void voidMethodsCompleteWithNullIncludingEarlyReturn() throws Exception {
        Object v = Transpile.load("t.Steps", IMPORTS + """
                public class Steps {
                    public final List<String> log = new ArrayList<>();

                    public async CompletableFuture<Void> run(boolean early) {
                        log.add("a");
                        await CompletableFuture.completedFuture("ignored");
                        if (early) {
                            return;
                        }
                        log.add("b");
                    }
                }
                """).getConstructor().newInstance();

        assertEquals(null, ((CompletableFuture<?>) call(v, "run", true)).get(5, TimeUnit.SECONDS));
        assertEquals(null, ((CompletableFuture<?>) call(v, "run", false)).get(5, TimeUnit.SECONDS));
        assertEquals(List.of("a", "a", "b"), field(v, "log"));
    }

    private static final String FAILURES = IMPORTS + """
            public class Failures {
                public async CompletableFuture<String> awaitFailed(CompletableFuture<String> f) {
                    String s = await f;
                    return s;
                }

                public async CompletableFuture<String> throwBeforeAwait(boolean fail) {
                    if (fail) {
                        throw new IllegalStateException("before");
                    }
                    return await CompletableFuture.completedFuture("ok");
                }

                public async CompletableFuture<Void> throwChecked() {
                    await CompletableFuture.completedFuture(1);
                    throw new IOException("checked");
                }
            }
            """;

    @Test
    void awaitRethrowsTheOriginalException() throws Exception {
        Object f = Transpile.load("t.Failures", FAILURES).getConstructor().newInstance();
        IOException cause = new IOException("io");

        CompletableFuture<String> direct = new CompletableFuture<>();
        CompletableFuture<?> r1 = (CompletableFuture<?>) call(f, "awaitFailed", direct);
        direct.completeExceptionally(cause);
        assertEquals(cause, failure(r1));

        // A dependent stage wraps the failure in CompletionException; await unwraps it.
        CompletableFuture<String> failed = CompletableFuture.failedFuture(cause);
        CompletableFuture<?> r2 = (CompletableFuture<?>) call(f, "awaitFailed", failed.thenApply(x -> x));
        assertEquals(cause, failure(r2));

        CompletableFuture<String> cancelled = new CompletableFuture<>();
        cancelled.cancel(false);
        CompletableFuture<?> r3 = (CompletableFuture<?>) call(f, "awaitFailed", cancelled);
        // Completed with CancellationException, so the async method's future reports as cancelled too.
        assertTrue(r3.isCancelled());
        assertThrows(java.util.concurrent.CancellationException.class, r3::join);
    }

    @Test
    void exceptionsFromTheBodyCompleteTheFutureInsteadOfBeingThrown() throws Exception {
        Object f = Transpile.load("t.Failures", FAILURES).getConstructor().newInstance();

        CompletableFuture<?> before = (CompletableFuture<?>) call(f, "throwBeforeAwait", true);
        assertEquals("before", failure(before).getMessage());
        assertEquals("ok", ((CompletableFuture<?>) call(f, "throwBeforeAwait", false)).join());

        CompletableFuture<?> checked = (CompletableFuture<?>) call(f, "throwChecked");
        assertInstanceOf(IOException.class, failure(checked));
    }

    @Test
    void localsGenericsVarStaticMethodsAndCompletionStages() throws Exception {
        Class<?> c = Transpile.load("t.Generic", IMPORTS + """
                import java.util.concurrent.CompletionStage;

                public class Generic {
                    public static async <T> CompletableFuture<List<T>> twice(T value) {
                        var list = new ArrayList<T>(); // 'var' with an inferred generic type
                        list.add(value);
                        T again = await CompletableFuture.completedFuture(value);
                        list.add(again);
                        return list;
                    }

                    public static async CompletableFuture<Integer> expressions(String s, int... extra) {
                        CompletionStage<String> stage = CompletableFuture.completedFuture(s).minimalCompletionStage();
                        int length = (await stage).length();
                        int[] values = {length, extra.length};
                        String text = "n=" + await CompletableFuture.completedFuture(values[0] + values[1]);
                        return Integer.parseInt(text.substring(2)) * 10;
                    }
                }
                """);

        assertEquals(List.of("v", "v"), ((CompletableFuture<?>) c.getMethod("twice", Object.class)
                .invoke(null, "v")).get(5, TimeUnit.SECONDS));
        assertEquals(50, ((CompletableFuture<?>) c.getMethod("expressions", String.class, int[].class)
                .invoke(null, "abc", new int[] {1, 2})).get(5, TimeUnit.SECONDS));
    }

    @Test
    void asyncMethodsCallEachOtherAcrossFilesAndImplementInterfaces() throws Exception {
        ClassLoader loader = Transpile.load(Map.of(
                "Greeter.jasync", """
                        package t;

                        import java.util.concurrent.CompletableFuture;

                        public interface Greeter {
                            CompletableFuture<String> name();

                            default async CompletableFuture<String> greet() {
                                String n = await name();
                                return "hello " + n;
                            }
                        }
                        """,
                "Service.jasync", """
                        package t;

                        import java.util.concurrent.CompletableFuture;

                        public class Service implements Greeter {
                            private final String who;

                            public Service(String who) {
                                this.who = who;
                            }

                            @Override
                            public async CompletableFuture<String> name() {
                                await CompletableFuture.runAsync(() -> { });
                                return this.who;
                            }

                            public async CompletableFuture<Integer> length() {
                                String greeting = await greet();
                                return greeting.length();
                            }
                        }
                        """));

        Object service = loader.loadClass("t.Service").getConstructor(String.class).newInstance("ann");
        assertEquals("hello ann", ((CompletableFuture<?>) call(service, "greet")).get(5, TimeUnit.SECONDS));
        assertEquals(9, ((CompletableFuture<?>) call(service, "length")).get(5, TimeUnit.SECONDS));
    }

    private static final String LOOPS = IMPORTS + """
            import java.util.concurrent.Executor;

            public class Loops {
                public async CompletableFuture<Long> sum(int count, Executor executor) {
                    long sum = 0;
                    for (int i = 0; i < count; i++) {
                        CompletableFuture<Integer> next = executor == null
                                ? CompletableFuture.completedFuture(i)
                                : CompletableFuture.supplyAsync(() -> 1, executor);
                        sum += await next;
                    }
                    return sum;
                }

                public async <T extends Iterable<String>> CompletableFuture<String> concat(T items) {
                    String s = "";
                    for (String x : items) {
                        s += await CompletableFuture.completedFuture(x);
                    }
                    return s;
                }

                public async <T> CompletableFuture<List<T>> all(List<CompletableFuture<? extends T>> futures) {
                    List<T> results = new ArrayList<>();
                    for (CompletableFuture<? extends T> f : futures) {
                        results.add(await f);
                    }
                    return results;
                }
            }
            """;

    @Test
    void manyCompletedAwaitsInALoopRunInConstantStackDepth() throws Exception {
        Object loops = Transpile.load("t.Loops", LOOPS).getConstructor().newInstance();
        CompletableFuture<?> result = (CompletableFuture<?>) call(loops, "sum", 200_000, null);
        assertEquals(199_999L * 200_000L / 2, result.get(30, TimeUnit.SECONDS));
    }

    @Test
    void manyAsynchronousAwaitsInALoop() throws Exception {
        Object loops = Transpile.load("t.Loops", LOOPS).getConstructor().newInstance();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<?> result = (CompletableFuture<?>) call(loops, "sum", 5_000, pool);
            assertEquals(5_000L, result.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void genericAsyncMethods() throws Exception {
        Object loops = Transpile.load("t.Loops", LOOPS).getConstructor().newInstance();
        CompletableFuture<?> result = (CompletableFuture<?>) call(loops, "all",
                List.of(CompletableFuture.completedFuture("a"), CompletableFuture.supplyAsync(() -> "b")));
        assertEquals(List.of("a", "b"), result.get(5, TimeUnit.SECONDS));
        assertEquals("xy", ((CompletableFuture<?>) call(loops, "concat", List.of("x", "y"))).get(5, TimeUnit.SECONDS));
    }
}

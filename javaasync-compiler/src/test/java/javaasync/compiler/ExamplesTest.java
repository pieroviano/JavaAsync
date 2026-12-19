package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/** The repository's examples must transpile, compile and run. */
class ExamplesTest {

    private static final Path EXAMPLES = Paths.get("..", "examples");
    private static final Path GOLDEN = Paths.get("src", "test", "resources", "golden");

    private static Map<String, String> examples() throws IOException {
        Map<String, String> sources = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(EXAMPLES)) {
            for (Path file : s.filter(p -> p.toString().endsWith(".jasync")).sorted().toList()) {
                sources.put(file.toString(), Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        assertFalse(sources.isEmpty(), "No examples found in " + EXAMPLES.toAbsolutePath());
        return sources;
    }

    private static ClassLoader loader;

    private static synchronized ClassLoader loader() throws IOException {
        if (loader == null) {
            loader = JavacHarness.compile(Transpile.toJava(examples()));
        }
        return loader;
    }

    private static Object create(String className, Object... args) throws Exception {
        for (Constructor<?> c : loader().loadClass(className).getConstructors()) {
            if (c.getParameterCount() == args.length) {
                return c.newInstance(args);
            }
        }
        throw new NoSuchMethodException(className);
    }

    private static Object await(Object target, String method, Object... args) throws Exception {
        CompletableFuture<?> future = start(target, method, args);
        return future.get(10, TimeUnit.SECONDS);
    }

    private static CompletableFuture<?> start(Object target, String method, Object... args) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return (CompletableFuture<?>) m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    private static Throwable failure(CompletableFuture<?> future) {
        return assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS)).getCause();
    }

    @Test
    void milestoneOneLoadsHello() throws Exception {
        assertEquals("HELLO", await(create("examples.milestone1.Example"), "loadAsync"));
    }

    @Test
    void compositionWithAllOfAndAnyOf() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Object c = create("examples.interop.Composition", pool);
            assertEquals("A B", await(c, "both", "a", "b"));
            assertTrue(List.of("X", "Y").contains(await(c, "first", List.of("x", "y"))));
            assertEquals(List.of("P", "Q", "R"), await(c, "all", List.of("p", "q", "r")));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void delaysRetriesAndTimeouts() throws Exception {
        Object t = create("examples.interop.Timing");
        AtomicInteger calls = new AtomicInteger();
        Supplier<CompletableFuture<String>> flaky = () -> calls.incrementAndGet() < 3
                ? CompletableFuture.failedFuture(new IOException("try again"))
                : CompletableFuture.completedFuture("ok after " + calls.get());
        assertEquals("ok after 3", await(t, "retry", flaky, 3, 1L));

        calls.set(-10);
        Throwable gaveUp = failure(start(t, "retry", flaky, 2, 1L));
        assertInstanceOf(IOException.class, gaveUp);
        assertEquals(-8, calls.get());

        CompletableFuture<String> never = new CompletableFuture<>();
        assertEquals("timed out after 20 ms", await(t, "withTimeout", never, 20L));
        assertEquals("default", await(t, "withDefault", never, 20L));
        assertFalse(never.isDone(), "the caller's future is left alone");
        assertEquals("fast", await(t, "withTimeout", CompletableFuture.completedFuture("fast"), 1_000L));
    }

    @Test
    void continuationsRunWhereTheAwaitedStageCompletes() throws Exception {
        ExecutorService source = Executors.newSingleThreadExecutor(r -> new Thread(r, "source"));
        ExecutorService target = Executors.newSingleThreadExecutor(r -> new Thread(r, "target"));
        try {
            Object threads = create("examples.interop.Threads");
            CompletableFuture<String> later = new CompletableFuture<>();
            CompletableFuture<?> result = start(threads, "trace", later, target);
            source.execute(() -> later.complete("v"));
            String caller = Thread.currentThread().getName();
            assertEquals("v: " + caller + " -> source, work on target", result.get(10, TimeUnit.SECONDS));

            String already = (String) await(threads, "trace", CompletableFuture.completedFuture("w"), target);
            assertEquals("w: " + caller + " -> " + caller + ", work on target", already);
        } finally {
            source.shutdownNow();
            target.shutdownNow();
        }
    }

    @Test
    void cooperativeCancellation() throws Exception {
        Object c = create("examples.interop.Cancellation");
        assertEquals(3, await(c, "work", 3, new CompletableFuture<Void>()));

        CompletableFuture<Void> signal = new CompletableFuture<>();
        CompletableFuture<?> work = start(c, "work", 1_000_000, signal);
        signal.complete(null);
        assertThrows(CancellationException.class, () -> work.get(10, TimeUnit.SECONDS));
        assertTrue(work.isCancelled());

        CompletableFuture<String> pending = new CompletableFuture<>();
        CompletableFuture<Void> stop = new CompletableFuture<>();
        CompletableFuture<?> waiting = start(c, "awaitUnlessCancelled", pending, stop);
        assertFalse(waiting.isDone());
        stop.complete(null);
        assertTrue(waiting.handle((v, e) -> e).get(10, TimeUnit.SECONDS) instanceof CancellationException);
        assertEquals("done", await(c, "awaitUnlessCancelled", CompletableFuture.completedFuture("done"),
                new CompletableFuture<Void>()));

        List<String> log = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        assertEquals(2, await(c, "cancellableWork", 2, log));
        assertEquals(List.of("stopped after 2 steps"), log);
        log.clear();
        CompletableFuture<?> stoppable = start(c, "cancellableWork", 1_000_000, log);
        assertTrue(stoppable.cancel(true));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (log.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(1, log.size());
        assertTrue(log.get(0).startsWith("stopped after "), log.get(0));
        assertTrue(stoppable.isCancelled());
    }

    @Test
    void asyncLambdas() throws Exception {
        java.util.function.Function<String, CompletableFuture<String>> fetch =
                k -> CompletableFuture.supplyAsync(() -> k + k);
        Object lambdas = create("examples.features.Lambdas", fetch);
        CompletableFuture<String> key = new CompletableFuture<>();
        CompletableFuture<?> length = start(lambdas, "lengthOf", key);
        key.complete("abc");
        assertEquals(6, length.get(10, TimeUnit.SECONDS));
        assertEquals("AABB", await(lambdas, "joinAll", List.of("a", "b")));
    }

    @Test
    void localTypesAndCaptures() throws Exception {
        java.util.function.Function<String, CompletableFuture<String>> fetch =
                k -> CompletableFuture.supplyAsync(() -> k + k);
        Object types = create("examples.features.LocalTypes", fetch);
        assertEquals(List.of("0:aa", "1:bb"), await(types, "labels", List.of("a", "b")));
        assertEquals("first kk, second kk, member, local", await(types, "sameNames", "k"));
        assertEquals("hello kk from kk", await(types, "greeting", "k"));
    }

    @Test
    void awaitOnExecutorAlwaysContinuesThere() throws Exception {
        ExecutorService ui = Executors.newSingleThreadExecutor(r -> new Thread(r, "ui"));
        try {
            Object e = create("examples.features.OnExecutor");
            assertEquals("x rendered on ui", await(e, "render", CompletableFuture.completedFuture("x"), ui));
            CompletableFuture<String> later = new CompletableFuture<>();
            CompletableFuture<?> result = start(e, "render", later, ui);
            later.complete("y");
            assertEquals("y rendered on ui", result.get(10, TimeUnit.SECONDS));
        } finally {
            ui.shutdownNow();
        }
    }

    @Test
    void consumingAsynchronousStreams() throws Exception {
        java.util.function.Function<String, CompletableFuture<String>> fetch =
                k -> CompletableFuture.supplyAsync(() -> k + k);
        Object streams = create("examples.features.Streams", fetch);

        try (java.util.concurrent.SubmissionPublisher<Integer> numbers =
                     new java.util.concurrent.SubmissionPublisher<>(Runnable::run, 16)) {
            CompletableFuture<?> sum = start(streams, "sumUntil", numbers, 10);
            for (int i = 1; i <= 4; i++) {
                numbers.submit(i);
            }
            assertEquals(10, sum.get(10, TimeUnit.SECONDS));
            assertEquals(0, numbers.getNumberOfSubscribers(), "breaking out of the loop cancels the subscription");
        }

        try (java.util.concurrent.SubmissionPublisher<String> keys = new java.util.concurrent.SubmissionPublisher<>()) {
            CompletableFuture<?> all = start(streams, "fetchAll", keys);
            keys.submit("a");
            keys.submit("b");
            keys.close();
            assertEquals(List.of("aa", "bb"), all.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void producingAsynchronousStreams() throws Exception {
        StringBuilder log = new StringBuilder();
        java.util.function.Function<String, CompletableFuture<String>> fetch =
                k -> CompletableFuture.supplyAsync(() -> k + k);
        Object producers = create("examples.features.StreamProducers", fetch, log);

        // A cold stream: nothing runs until the first request, and the body waits for demand at every item.
        java.util.concurrent.Flow.Publisher<String> values = (java.util.concurrent.Flow.Publisher<String>) invoke(
                producers, "values", List.of("a", "b", "c"));
        assertEquals("", log.toString());
        List<String> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        java.util.concurrent.Flow.Subscription[] subscription = new java.util.concurrent.Flow.Subscription[1];
        values.subscribe(new java.util.concurrent.Flow.Subscriber<String>() {
            @Override
            public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                subscription[0] = s;
            }

            @Override
            public void onNext(String item) {
                received.add(item);
            }

            @Override
            public void onError(Throwable t) {
                done.completeExceptionally(t);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        assertEquals("", log.toString());
        subscription[0].request(1);
        for (int i = 0; i < 1000 && received.isEmpty(); i++) {
            Thread.sleep(1);
        }
        assertEquals(List.of("aa"), received);
        // After an item the body runs on to the next yield return, and waits there for a request.
        for (int i = 0; i < 1000 && !log.toString().contains("fetch b"); i++) {
            Thread.sleep(1);
        }
        Thread.sleep(50);
        assertEquals("fetch a\nfetch b\n", log.toString(), "the body waits at the second yield return");
        subscription[0].cancel();
        for (int i = 0; i < 1000 && !log.toString().endsWith("closed\n"); i++) {
            Thread.sleep(1);
        }
        assertEquals("fetch a\nfetch b\nclosed\n", log.toString(), "cancelling runs the finally block");
        assertEquals(List.of("aa"), received, "the item that was waiting is not sent");
        assertFalse(done.isDone(), "no completion after a cancel");

        // Streams compose with for (await ...): the numbers 0..9, the even ones, doubled.
        java.util.concurrent.Flow.Publisher<Integer> numbers = (java.util.concurrent.Flow.Publisher<Integer>) invoke(
                producers, "range", 0, 10);
        java.util.concurrent.Flow.Publisher<Integer> evens = (java.util.concurrent.Flow.Publisher<Integer>) invoke(
                producers, "evensDoubled", numbers);
        List<Integer> doubled = new java.util.concurrent.CopyOnWriteArrayList<>();
        CompletableFuture<Void> finished = new CompletableFuture<>();
        evens.subscribe(new java.util.concurrent.Flow.Subscriber<Integer>() {
            @Override
            public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Integer item) {
                doubled.add(item);
            }

            @Override
            public void onError(Throwable t) {
                finished.completeExceptionally(t);
            }

            @Override
            public void onComplete() {
                finished.complete(null);
            }
        });
        finished.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(0, 4, 8, 12, 16), doubled);
    }

    private static Object invoke(Object target, String method, Object... args) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @Test
    void streamLambdas() throws Exception {
        StringBuilder log = new StringBuilder();
        java.util.function.Function<String, CompletableFuture<String>> fetch =
                k -> CompletableFuture.supplyAsync(() -> k + k);
        Object lambdas = create("examples.features.StreamLambdas", fetch, log);

        // Every call of the function is a new, cold stream.
        java.util.function.Function<Integer, java.util.concurrent.Flow.Publisher<Integer>> upTo =
                (java.util.function.Function<Integer, java.util.concurrent.Flow.Publisher<Integer>>) invoke(lambdas, "upTo");
        java.util.concurrent.Flow.Publisher<Integer> three = upTo.apply(3);
        assertTrue(three != upTo.apply(3));
        List<Integer> numbers = new java.util.concurrent.CopyOnWriteArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        three.subscribe(new java.util.concurrent.Flow.Subscriber<Integer>() {
            @Override
            public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Integer item) {
                numbers.add(item);
            }

            @Override
            public void onError(Throwable t) {
                done.completeExceptionally(t);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        done.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(1, 2, 3), numbers);

        // A stream lambda that consumes another stream, and passes on the cancel.
        java.util.function.Function<java.util.concurrent.Flow.Publisher<String>,
                java.util.concurrent.Flow.Publisher<String>> fetched =
                (java.util.function.Function<java.util.concurrent.Flow.Publisher<String>,
                        java.util.concurrent.Flow.Publisher<String>>) invoke(lambdas, "fetched");
        try (java.util.concurrent.SubmissionPublisher<String> keys = new java.util.concurrent.SubmissionPublisher<>()) {
            List<String> received = new java.util.concurrent.CopyOnWriteArrayList<>();
            java.util.concurrent.Flow.Subscription[] subscription = new java.util.concurrent.Flow.Subscription[1];
            fetched.apply(keys).subscribe(new java.util.concurrent.Flow.Subscriber<String>() {
                @Override
                public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                    subscription[0] = s;
                    s.request(1);
                }

                @Override
                public void onNext(String item) {
                    received.add(item);
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            keys.submit("a");
            for (int i = 0; i < 1000 && received.isEmpty(); i++) {
                Thread.sleep(1);
            }
            assertEquals(List.of("aa"), received);
            subscription[0].cancel();
            keys.submit("b"); // the body waits for the next key: it stops there
            for (int i = 0; i < 1000 && !log.toString().endsWith("closed\n"); i++) {
                Thread.sleep(1);
            }
            assertEquals("fetch a\nclosed\n", log.toString());
        }

        // A stream lambda inside an async method, with a variable that the method keeps across an await.
        assertEquals(List.of("p--x", "p--xx", "p--y", "p--yy"),
                await(lambdas, "labelled", "p", List.of("x", "y")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancellableLambdas() throws Exception {
        java.util.Map<String, CompletableFuture<String>> futures = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.function.Function<String, CompletableFuture<String>> fetch =
                k -> futures.computeIfAbsent(k, x -> new CompletableFuture<>());
        List<String> log = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Object lambdas = create("examples.features.CancellableLambdas", fetch, log);

        // Without a cancel it fetches every key.
        java.util.function.Function<List<String>, CompletableFuture<Integer>> fetchAll =
                (java.util.function.Function<List<String>, CompletableFuture<Integer>>) invoke(lambdas, "fetchAll");
        futures.put("a", CompletableFuture.completedFuture("xx"));
        futures.put("b", CompletableFuture.completedFuture("yyy"));
        assertEquals(5, fetchAll.apply(List.of("a", "b")).get(10, TimeUnit.SECONDS));
        assertEquals(List.of("fetched 5 characters"), log);

        // A cancel stops it at the await that follows; finally runs, and the awaited stage is left alone.
        log.clear();
        CompletableFuture<String> gate = new CompletableFuture<>();
        futures.put("c", gate);
        CompletableFuture<Integer> stopped = fetchAll.apply(List.of("a", "c", "b"));
        assertFalse(stopped.isDone());
        assertTrue(stopped.cancel(true));
        gate.complete("zzzz");
        assertEquals(List.of("fetched 2 characters"), log);
        assertFalse(gate.isCancelled());

        java.util.function.BiFunction<String, String, CompletableFuture<String>> joined =
                (java.util.function.BiFunction<String, String, CompletableFuture<String>>) invoke(lambdas, "joined");
        assertEquals("xxyyy", joined.apply("a", "b").get(10, TimeUnit.SECONDS));

        // Two calls of one lambda: the loser of the race stops at its next await.
        log.clear();
        futures.clear();
        CompletableFuture<?> race = start(lambdas, "firstOf", "p", "q");
        futures.get("p").complete("p1");
        futures.get("p1").complete("P");
        assertEquals("P", race.get(10, TimeUnit.SECONDS));
        assertEquals(List.of("ended p"), log);
        futures.get("q").complete("q1");
        assertEquals(List.of("ended p", "ended q"), log);
        assertFalse(futures.containsKey("q1"), "the cancelled call did not go on to fetch");
    }

    @Test
    void awaitInSwitches() throws Exception {
        Object s = create("examples.features.Switches");
        Class<?> status = loader().loadClass("examples.features.Switches$Status");
        Object[] values = status.getEnumConstants();
        CompletableFuture<String> reason = new CompletableFuture<>();
        CompletableFuture<?> late = start(s, "label", CompletableFuture.completedFuture(values[1]), reason);
        assertFalse(late.isDone());
        reason.complete("weather");
        assertEquals("late: weather", late.get(10, TimeUnit.SECONDS));
        assertEquals("on its way", await(s, "label", CompletableFuture.completedFuture(values[0]), reason));
        assertEquals("waiting for weather", await(s, "label", CompletableFuture.completedFuture(values[2]), reason));

        CompletableFuture<String> unit = CompletableFuture.completedFuture("kg");
        assertEquals("nothing", await(s, "describe", null, unit));
        assertEquals("3 kg", await(s, "describe", 3, unit));
        assertEquals("other", await(s, "describe", -3, unit));
        assertEquals("text: t", await(s, "describe", "t", unit));
    }

    /** Generated code is meant to be read: review changes to these files like any other code change. */
    @Test
    void generatedCodeMatchesGoldenFiles() throws IOException {
        Map<String, String> java = Transpile.toJava(examples());
        for (Map.Entry<String, String> e : java.entrySet()) {
            Path golden = GOLDEN.resolve(e.getKey());
            assertEquals(normalize(Files.readString(golden, StandardCharsets.UTF_8)), normalize(e.getValue()),
                    "Generated " + e.getKey() + " differs from " + golden);
        }
    }

    private static String normalize(String text) {
        return text.replace("\r\n", "\n");
    }

    /** The same inputs always produce the same output, whatever their order. */
    @Test
    void generationIsDeterministic() throws IOException {
        Map<String, String> sources = examples();
        Map<String, String> first = Transpile.toJava(sources);
        Map<String, String> reversed = new LinkedHashMap<>();
        List<String> names = new java.util.ArrayList<>(sources.keySet());
        java.util.Collections.reverse(names);
        names.forEach(n -> reversed.put(n, sources.get(n)));
        for (int i = 0; i < 3; i++) {
            assertEquals(first, Transpile.toJava(sources));
            assertEquals(first, Transpile.toJava(reversed));
        }
    }
}

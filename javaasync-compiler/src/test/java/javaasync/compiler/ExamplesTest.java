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

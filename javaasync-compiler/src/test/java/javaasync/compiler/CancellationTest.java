package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/** {@code async(cancellable)}: an await that follows the cancellation of the method's own future throws. */
class CancellationTest {

    private static final String SOURCE = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CancellationException;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Executor;
            import java.util.concurrent.atomic.AtomicReference;

            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public final AtomicReference<CompletableFuture<?>> self = new AtomicReference<>();

                public async(cancellable) CompletableFuture<String> cancellable(CompletableFuture<String> gate) {
                    log.add("start");
                    String s = await gate;
                    log.add("after " + s);
                    return s;
                }

                public async CompletableFuture<String> plain(CompletableFuture<String> gate) {
                    log.add("start");
                    String s = await gate;
                    log.add("after " + s);
                    return s;
                }

                public async(cancellable) CompletableFuture<String> catching(CompletableFuture<String> gate) {
                    try {
                        await gate;
                        log.add("not reached");
                        return "no";
                    } catch (CancellationException e) {
                        log.add("caught " + e.getClass().getSimpleName());
                    }
                    return "recovered";
                }

                public async(cancellable) CompletableFuture<String> runtimeCatch(CompletableFuture<String> gate) {
                    try {
                        return await gate;
                    } catch (RuntimeException e) {
                        log.add("runtime " + e.getClass().getSimpleName());
                        throw e;
                    }
                }

                public async(cancellable) CompletableFuture<String> withFinally(CompletableFuture<String> gate) {
                    try {
                        return await gate;
                    } finally {
                        log.add("finally");
                    }
                }

                public async(cancellable) CompletableFuture<String> awaitInFinally(CompletableFuture<String> f,
                                                                                    CompletableFuture<Integer> g) {
                    try {
                        return await f;
                    } finally {
                        log.add("fin start");
                        int y = await g;
                        log.add("fin after " + y);
                    }
                }

                public async(cancellable) CompletableFuture<String> onExecutor(CompletableFuture<String> gate,
                                                                                Executor ex) {
                    String s = await gate on ex;
                    log.add("after " + s);
                    return s;
                }

                public async(cancellable) CompletableFuture<String> failing(CompletableFuture<String> gate) {
                    return await gate;
                }

                /** Cancels its own future, then awaits a stage that is already complete. */
                public async(cancellable) CompletableFuture<String> cancelsItself(CompletableFuture<String> gate) {
                    await gate;
                    self.get().cancel(true);
                    log.add("cancelled");
                    String s = await CompletableFuture.completedFuture("done");
                    log.add("not reached " + s);
                    return s;
                }

                public async CompletableFuture<String> plainCancelsItself(CompletableFuture<String> gate) {
                    await gate;
                    self.get().cancel(true);
                    String s = await CompletableFuture.completedFuture("done");
                    log.add("ran to the end " + s);
                    return s;
                }

                public async(cancellable) CompletableFuture<Integer> loop(CompletableFuture<String> gate) {
                    int n = 0;
                    for (int i = 0; i < 3; i++) {
                        await gate;
                        log.add("step " + i);
                        n++;
                    }
                    return n;
                }

                public async(cancellable) CompletableFuture<Void> voidMethod(CompletableFuture<String> gate) {
                    await gate;
                    log.add("not reached");
                }
            }
            """;

    private static Object create() throws Exception {
        return Transpile.load("t.Case", SOURCE).getConstructor().newInstance();
    }

    @SuppressWarnings("unchecked")
    private static <T> CompletableFuture<T> call(Object target, String method, Object... args) throws Exception {
        for (var m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return (CompletableFuture<T>) m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @SuppressWarnings("unchecked")
    private static List<String> log(Object target) throws Exception {
        return (List<String>) target.getClass().getField("log").get(target);
    }

    @SuppressWarnings("unchecked")
    private static void setSelf(Object target, CompletableFuture<?> future) throws Exception {
        ((java.util.concurrent.atomic.AtomicReference<CompletableFuture<?>>) target.getClass().getField("self")
                .get(target)).set(future);
    }

    @Test
    void cancelledWhileSuspendedStopsAtTheAwait() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "cancellable", gate);
        assertEquals(List.of("start"), log(c));

        assertTrue(result.cancel(true));
        gate.complete("v");

        assertEquals(List.of("start"), log(c));
        assertTrue(result.isCancelled());
        assertThrows(CancellationException.class, result::get);
    }

    @Test
    void cancelledWhileSuspendedOnAFailingStageStillThrowsCancellation() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "failing", gate);
        result.cancel(true);
        gate.completeExceptionally(new IllegalStateException("boom"));
        assertTrue(result.isCancelled());
    }

    @Test
    void cancelledAfterCompletionHasNoEffect() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "cancellable", gate);
        gate.complete("v");

        assertFalse(result.cancel(true));
        assertEquals("v", result.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("start", "after v"), log(c));
    }

    @Test
    void notCancelledMeansNoChange() throws Exception {
        Object c = create();
        assertEquals("v", call(c, "cancellable", CompletableFuture.completedFuture("v")).get(5, TimeUnit.SECONDS));
        assertEquals(List.of("start", "after v"), log(c));
        Object d = create();
        CompletableFuture<String> failed = CompletableFuture.failedFuture(new IllegalStateException("boom"));
        ExecutionException e = assertThrows(ExecutionException.class, () -> call(d, "failing", failed).get());
        assertTrue(e.getCause() instanceof IllegalStateException);
    }

    @Test
    void cancelledBeforeTheContinuationRunsOnAnExecutor() throws Exception {
        Object c = create();
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        Executor manual = queue::add;
        CompletableFuture<String> result = call(c, "onExecutor", CompletableFuture.completedFuture("v"), manual);
        assertEquals(1, queue.size());

        result.cancel(true);
        queue.poll().run();

        assertEquals(List.of(), log(c));
        assertTrue(result.isCancelled());
    }

    @Test
    void anAwaitThatWouldContinueAtOnceThrowsAfterTheMethodCancelledItself() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "cancelsItself", gate);
        setSelf(c, result);
        gate.complete("v");

        assertEquals(List.of("cancelled"), log(c));
        assertTrue(result.isCancelled());
    }

    @Test
    void aPlainAsyncMethodThatIsCancelledRunsToTheEnd() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "plain", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("start", "after v"), log(c));
        assertTrue(result.isCancelled());

        Object d = create();
        CompletableFuture<String> gate2 = new CompletableFuture<>();
        CompletableFuture<String> result2 = call(d, "plainCancelsItself", gate2);
        setSelf(d, result2);
        gate2.complete("v");
        assertEquals(List.of("ran to the end done"), log(d));
    }

    @Test
    void catchOfCancellationExceptionRunsAndTheValueIsDiscarded() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "catching", gate);
        result.cancel(true);
        gate.complete("v");

        assertEquals(List.of("caught CancellationException"), log(c));
        assertTrue(result.isCancelled());
        assertThrows(CancellationException.class, result::get);
    }

    @Test
    void aCatchOfRuntimeExceptionSeesTheCancellation() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "runtimeCatch", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("runtime CancellationException"), log(c));
    }

    @Test
    void finallyRunsExactlyOnce() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "withFinally", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of("finally"), log(c));
        gate.complete("w");
        assertEquals(List.of("finally"), log(c));
    }

    @Test
    void anAwaitInFinallyAfterTheCancellationThrowsToo() throws Exception {
        Object c = create();
        CompletableFuture<String> f = new CompletableFuture<>();
        CompletableFuture<Integer> g = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "awaitInFinally", f, g);
        result.cancel(true);
        f.complete("v");
        g.complete(1);
        assertEquals(List.of("fin start"), log(c));
        assertTrue(result.isCancelled());
    }

    @Test
    void aLoopStopsAtTheFirstAwaitAfterTheCancellation() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<Integer> result = call(c, "loop", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of(), log(c));

        Object d = create();
        assertEquals(3, call(d, "loop", CompletableFuture.completedFuture("v")).get(5, TimeUnit.SECONDS));
        assertEquals(List.of("step 0", "step 1", "step 2"), log(d));
    }

    @Test
    void aVoidMethodIsCancellable() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<Void> result = call(c, "voidMethod", gate);
        result.cancel(true);
        gate.complete("v");
        assertEquals(List.of(), log(c));
    }

    @Test
    void completedFromAnotherThreadWhileSuspended() throws Exception {
        Object c = create();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> result = call(c, "cancellable", gate);
        Thread t = new Thread(() -> {
            result.cancel(true);
            gate.complete("v");
        });
        t.start();
        t.join();
        assertEquals(List.of("start"), log(c));
        assertTrue(result.isCancelled());
    }
}

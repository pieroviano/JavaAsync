package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import javaasync.compiler.AsyncStreamTest.Probe;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Async lambdas whose target returns a {@code Flow.Publisher}: the stream lambda is the lambda form of an async stream
 * method. It runs with items that are available at once and with items that arrive later on another thread.
 */
class AsyncStreamLambdaTest {

    private static final String SOURCE = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Flow;
            import java.util.concurrent.TimeUnit;
            import java.util.function.Function;
            import java.util.function.Supplier;

            public class Lam {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;

                <T> CompletableFuture<T> v(T value) {
                    log.add("v:" + value);
                    CompletableFuture<T> f = new CompletableFuture<>();
                    if (delayed) {
                        CompletableFuture.delayedExecutor(1, TimeUnit.MILLISECONDS).execute(() -> f.complete(value));
                    } else {
                        f.complete(value);
                    }
                    return f;
                }

                interface Streams {
                    Flow.Publisher<String> open(String name);
                }

                public Function<Integer, Flow.Publisher<Integer>> multiples(int count) {
                    return async k -> {
                        log.add("body " + k);
                        for (int i = 1; i <= count; i++) {
                            yield return i * k;
                        }
                    };
                }

                public Supplier<Flow.Publisher<String>> empty() {
                    return async () -> {
                        log.add("empty body");
                    };
                }

                public Supplier<Flow.Publisher<String>> endsEarly(boolean stop) {
                    return async () -> {
                        yield return "first";
                        if (stop) {
                            return;
                        }
                        yield return "second";
                    };
                }

                public Supplier<Flow.Publisher<Integer>> awaited() {
                    return async () -> {
                        for (int i = 1; i <= 3; i++) {
                            int x = await v(i);
                            yield return x * 10;
                            yield return await v(x) + 1;
                        }
                        log.add("done");
                    };
                }

                public Supplier<Flow.Publisher<String>> guarded() {
                    return async () -> {
                        try {
                            log.add("open");
                            yield return "a";
                            yield return "b";
                            yield return "c";
                        } finally {
                            log.add("finally");
                        }
                    };
                }

                public Function<CompletableFuture<String>, Flow.Publisher<String>> guardedAwait() {
                    return async gate -> {
                        try {
                            yield return "a";
                            String s = await gate;
                            yield return s;
                        } finally {
                            log.add("finally");
                        }
                    };
                }

                public Supplier<Flow.Publisher<Integer>> failing(int at) {
                    return async () -> {
                        for (int i = 0; i < 5; i++) {
                            if (i == at) {
                                throw new IllegalStateException("boom " + i);
                            }
                            yield return i;
                        }
                    };
                }

                public Function<Flow.Publisher<Integer>, Flow.Publisher<Integer>> doubled() {
                    return async source -> {
                        for (await Integer x : source) {
                            yield return x * 2;
                        }
                    };
                }

                public Flow.Publisher<String> viaInterface(String n) {
                    Streams streams = async name -> {
                        yield return name;
                        yield return name + await v("!");
                    };
                    return streams.open(n);
                }

                /** The lambda changes its own captured copy of the parameter: each subscriber starts again. */
                public Function<Integer, Flow.Publisher<Integer>> countdown() {
                    return async n -> {
                        int left = n;
                        while (left > 0) {
                            yield return left--;
                        }
                    };
                }

                static <R> Flow.Publisher<R> make(Supplier<Flow.Publisher<R>> source) {
                    return source.get();
                }

                public Flow.Publisher<String> generic() {
                    return make(async () -> {
                        yield return "a";
                        yield return await v("b");
                    });
                }

                public async CompletableFuture<List<Integer>> inMethod(int n) {
                    int base = await v(100);
                    String label = "x" + await v(n);
                    Supplier<Flow.Publisher<Integer>> source = async () -> {
                        for (int i = 0; i < n; i++) {
                            yield return base + i + await v(label.length());
                        }
                    };
                    List<Integer> out = new ArrayList<>();
                    for (await Integer item : source.get()) {
                        out.add(item);
                    }
                    return out;
                }

                public async CompletableFuture<List<Integer>> consume(Supplier<Flow.Publisher<Integer>> source, int stopAfter) {
                    List<Integer> out = new ArrayList<>();
                    for (await Integer item : source.get()) {
                        out.add(item);
                        if (out.size() == stopAfter) {
                            break;
                        }
                    }
                    return out;
                }

                public async Flow.Publisher<Integer> methodWithLambda(int n) {
                    Function<Integer, Flow.Publisher<Integer>> twice = async k -> {
                        yield return k;
                        yield return k;
                    };
                    for (await Integer x : twice.apply(n)) {
                        yield return x + 1;
                    }
                }
            }
            """;

    private static Class<?> lam;

    @BeforeAll
    static void compile() throws Exception {
        lam = Transpile.load("t.Lam", SOURCE);
    }

    private static Object newLam(boolean delayed) throws Exception {
        Object o = lam.getConstructor().newInstance();
        lam.getField("delayed").setBoolean(o, delayed);
        return o;
    }

    @SuppressWarnings("unchecked")
    private static <T> T call(Object target, String method, Object... args) throws Exception {
        for (var m : lam.getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return (T) m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @SuppressWarnings("unchecked")
    private static List<String> log(Object target) throws Exception {
        return (List<String>) lam.getField("log").get(target);
    }

    @Test
    void callingTheLambdaRunsNothing() throws Exception {
        Object l = newLam(false);
        Function<Integer, Flow.Publisher<Integer>> f = call(l, "multiples", 3);

        Flow.Publisher<Integer> p = f.apply(2);

        assertTrue(log(l).isEmpty());
        p.subscribe(Probe.manual());
        assertTrue(log(l).isEmpty(), "subscribing does not start the body either");
    }

    @Test
    void theBodyStartsAtTheFirstRequestAndSendsOnlyWhatWasRequested() throws Exception {
        Object l = newLam(false);
        Function<Integer, Flow.Publisher<Integer>> f = call(l, "multiples", 4);
        Probe<Integer> probe = Probe.manual();
        f.apply(10).subscribe(probe);

        probe.subscription.request(1);
        assertEquals(List.of("body 10"), log(l));
        assertEquals(List.of("subscribe", "10"), probe.events);

        probe.subscription.request(2);
        assertEquals(List.of("subscribe", "10", "20", "30"), probe.events);

        probe.subscription.request(5);
        assertEquals(List.of("subscribe", "10", "20", "30", "40", "complete"), probe.events);
    }

    @Test
    void everyCallOfTheLambdaIsANewPublisher() throws Exception {
        Object l = newLam(false);
        Function<Integer, Flow.Publisher<Integer>> f = call(l, "multiples", 2);
        Flow.Publisher<Integer> a = f.apply(1);
        Flow.Publisher<Integer> b = f.apply(5);
        Probe<Integer> pa = Probe.unbounded();
        Probe<Integer> pb = Probe.unbounded();

        a.subscribe(pa);
        b.subscribe(pb);

        assertTrue(a != b);
        assertEquals(List.of("subscribe", "1", "2", "complete"), pa.events);
        assertEquals(List.of("subscribe", "5", "10", "complete"), pb.events);
    }

    @Test
    void twoSubscribersRunTheBodyEachFromTheStart() throws Exception {
        Object l = newLam(false);
        Function<Integer, Flow.Publisher<Integer>> f = call(l, "countdown");
        Flow.Publisher<Integer> p = f.apply(3);
        Probe<Integer> a = Probe.unbounded();
        Probe<Integer> b = Probe.manual();

        p.subscribe(a);
        p.subscribe(b);
        b.subscription.request(2);

        assertEquals(List.of("subscribe", "3", "2", "1", "complete"), a.events);
        assertEquals(List.of("subscribe", "3", "2"), b.events);
        b.subscription.request(5);
        assertEquals(List.of("subscribe", "3", "2", "1", "complete"), b.events);
    }

    @Test
    void anEmptyStreamLambdaCompletesAtTheFirstRequest() throws Exception {
        Object l = newLam(false);
        Supplier<Flow.Publisher<String>> s = call(l, "empty");
        Probe<String> probe = Probe.manual();
        s.get().subscribe(probe);
        assertEquals(List.of("subscribe"), probe.events);
        assertTrue(log(l).isEmpty());

        probe.subscription.request(1);

        assertEquals(List.of("subscribe", "complete"), probe.events);
        assertEquals(List.of("empty body"), log(l));
    }

    @Test
    void returnEndsTheStream() throws Exception {
        Object l = newLam(false);
        Supplier<Flow.Publisher<String>> stopping = call(l, "endsEarly", true);
        Supplier<Flow.Publisher<String>> going = call(l, "endsEarly", false);
        Probe<String> a = Probe.unbounded();
        Probe<String> b = Probe.unbounded();
        stopping.get().subscribe(a);
        going.get().subscribe(b);

        assertEquals(List.of("subscribe", "first", "complete"), a.events);
        assertEquals(List.of("subscribe", "first", "second", "complete"), b.events);
    }

    @Test
    void awaitsInsideTheBodyWorkWithCompleteAndLateFutures() throws Exception {
        for (boolean delayed : new boolean[] {false, true}) {
            Object l = newLam(delayed);
            Supplier<Flow.Publisher<Integer>> s = call(l, "awaited");
            Probe<Integer> probe = Probe.oneAtATime();
            s.get().subscribe(probe);
            probe.await();

            assertEquals(List.of("subscribe", "10", "2", "20", "3", "30", "4", "complete"), probe.events,
                    "delayed=" + delayed);
            assertEquals(List.of("v:1", "v:1", "v:2", "v:2", "v:3", "v:3", "done"), log(l), "delayed=" + delayed);
        }
    }

    @Test
    void anExceptionInTheBodyEndsTheStreamWithAnError() throws Exception {
        Object l = newLam(false);
        Supplier<Flow.Publisher<Integer>> s = call(l, "failing", 2);
        Probe<Integer> probe = Probe.unbounded();
        s.get().subscribe(probe);

        assertEquals(List.of("subscribe", "0", "1", "error IllegalStateException: boom 2"), probe.events);
    }

    @Test
    void cancellingInsideOnNextStopsAtTheYieldAndRunsFinallyOnce() throws Exception {
        Object l = newLam(false);
        Supplier<Flow.Publisher<String>> s = call(l, "guarded");
        Probe<String> probe = Probe.oneAtATime();
        probe.cancelAt = 2;
        s.get().subscribe(probe);

        assertEquals(List.of("subscribe", "a", "b"), probe.events, "nothing after the cancel");
        assertEquals(List.of("open", "finally"), log(l));
    }

    @Test
    void cancellingWhileTheBodyWaitsForDemandRunsFinallyAtOnce() throws Exception {
        Object l = newLam(false);
        Supplier<Flow.Publisher<String>> s = call(l, "guarded");
        Probe<String> probe = Probe.manual();
        s.get().subscribe(probe);
        probe.subscription.request(1);
        assertEquals(List.of("open"), log(l));

        probe.subscription.cancel();
        probe.subscription.cancel();

        assertEquals(List.of("open", "finally"), log(l));
        assertEquals(List.of("subscribe", "a"), probe.events);
    }

    @Test
    void cancellingWhileAwaitingStopsWhenTheAwaitResumes() throws Exception {
        Object l = newLam(false);
        Function<CompletableFuture<String>, Flow.Publisher<String>> f = call(l, "guardedAwait");
        CompletableFuture<String> gate = new CompletableFuture<>();
        Probe<String> probe = Probe.oneAtATime();
        f.apply(gate).subscribe(probe);
        assertEquals(List.of("subscribe", "a"), probe.events);

        probe.subscription.cancel();
        gate.complete("late");

        assertEquals(List.of("subscribe", "a"), probe.events, "no signal after the cancel");
        assertEquals(List.of("finally"), log(l));
    }

    @Test
    void forAwaitOverTheLambdaPublisherInAnAsyncMethod() throws Exception {
        for (boolean delayed : new boolean[] {false, true}) {
            Object l = newLam(delayed);
            CompletableFuture<List<Integer>> result = call(l, "inMethod", 3);

            assertEquals(List.of(102, 103, 104), result.get(10, TimeUnit.SECONDS), "delayed=" + delayed);
        }
    }

    @Test
    void leavingForAwaitCancelsTheLambdaStream() throws Exception {
        Object l = newLam(false);
        Supplier<Flow.Publisher<Integer>> numbers = call(l, "awaited");
        CompletableFuture<List<Integer>> result = call(l, "consume", numbers, 2);

        assertEquals(List.of(10, 2), result.get(10, TimeUnit.SECONDS));
        assertEquals(List.of("v:1", "v:1", "v:2"), log(l), "the body ran up to its next await, then stopped");
    }

    @Test
    void aStreamLambdaCanConsumeAnotherStream() throws Exception {
        Object l = newLam(false);
        Function<Flow.Publisher<Integer>, Flow.Publisher<Integer>> doubled = call(l, "doubled");
        Function<Integer, Flow.Publisher<Integer>> source = call(l, "multiples", 3);
        Probe<Integer> probe = Probe.oneAtATime();

        doubled.apply(source.apply(5)).subscribe(probe);
        probe.await();

        assertEquals(List.of("subscribe", "10", "20", "30", "complete"), probe.events);
    }

    @Test
    void aUserInterfaceAndAGenericMethodAreTargets() throws Exception {
        Object l = newLam(true);
        Flow.Publisher<String> a = call(l, "viaInterface", "n");
        Probe<String> pa = Probe.unbounded();
        a.subscribe(pa);
        pa.await();
        assertEquals(List.of("subscribe", "n", "n!", "complete"), pa.events);

        Flow.Publisher<String> g = call(l, "generic");
        Probe<String> pg = Probe.unbounded();
        g.subscribe(pg);
        pg.await();
        assertEquals(List.of("subscribe", "a", "b", "complete"), pg.events);
    }

    @Test
    void aStreamLambdaInsideAStreamMethodHasItsOwnFrame() throws Exception {
        Object l = newLam(false);
        Flow.Publisher<Integer> p = call(l, "methodWithLambda", 7);
        Probe<Integer> probe = Probe.oneAtATime();
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "8", "8", "complete"), probe.events);
    }

    @Test
    void requestingOneInsideOnNextRunsInConstantStack() throws Exception {
        Object l = newLam(false);
        Function<Integer, Flow.Publisher<Integer>> f = call(l, "multiples", 200_000);
        CompletableFuture<Void> done = new CompletableFuture<>();
        long[] total = {0};
        List<Throwable> errors = new ArrayList<>();
        f.apply(1).subscribe(new Flow.Subscriber<>() {
            Flow.Subscription sub;

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                sub = subscription;
                sub.request(1);
            }

            @Override
            public void onNext(Integer item) {
                total[0] += item;
                sub.request(1);
            }

            @Override
            public void onError(Throwable t) {
                errors.add(t);
                done.complete(null);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });

        done.get(30, TimeUnit.SECONDS);
        assertEquals(List.of(), errors);
        assertEquals(200_000L * 200_001L / 2, total[0]);
    }
}

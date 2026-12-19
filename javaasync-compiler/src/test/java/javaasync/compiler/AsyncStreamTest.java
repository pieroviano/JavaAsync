package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** {@code async Flow.Publisher<T>} with {@code yield return}: cold streams that honor demand. */
class AsyncStreamTest {

    private static final String SOURCE = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Flow;
            import java.util.concurrent.TimeUnit;

            public class Streams {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;
                public final String prefix;

                public Streams() {
                    this("p");
                }

                public Streams(String prefix) {
                    this.prefix = prefix;
                }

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

                public async Flow.Publisher<Integer> range(int from, int to) {
                    log.add("body " + from);
                    for (int i = from; i < to; i++) {
                        yield return i;
                    }
                }

                /** The parameter is changed by the body: each subscriber must see the value it was called with. */
                public async Flow.Publisher<Integer> countdown(int n) {
                    while (n > 0) {
                        yield return n--;
                    }
                }

                public async java.util.concurrent.Flow.Publisher<String> empty() {
                    log.add("empty body");
                }

                public async Flow.Publisher<Integer> awaited(int n) {
                    for (int i = 1; i <= n; i++) {
                        int x = await v(i);
                        yield return x * 10;
                        yield return await v(x) + 1;
                    }
                    log.add("done");
                }

                public async Flow.Publisher<String> guarded() {
                    try {
                        log.add("open");
                        yield return "a";
                        yield return "b";
                        yield return "c";
                    } finally {
                        log.add("finally");
                    }
                }

                public async Flow.Publisher<String> guardedAwait(CompletableFuture<String> gate) {
                    try {
                        yield return "a";
                        String s = await gate;
                        yield return s;
                    } finally {
                        log.add("finally");
                    }
                }

                /** Catch clauses around a yield return must not absorb the stop of the stream. */
                public async Flow.Publisher<Integer> catching(int n) {
                    int i = 0;
                    try {
                        while (i < n) {
                            try {
                                yield return i++;
                            } catch (RuntimeException e) {
                                log.add("caught:" + e.getMessage());
                            }
                        }
                    } finally {
                        log.add("end");
                    }
                }

                public async Flow.Publisher<Integer> catchingAwait(CompletableFuture<Integer> gate, int n) {
                    try {
                        for (int i = 0; i < n; i++) {
                            try {
                                yield return await gate;
                            } catch (Exception e) {
                                log.add("caught:" + e.getMessage());
                            }
                        }
                    } finally {
                        log.add("end");
                    }
                }

                public async Flow.Publisher<Integer> inSwitch(int k) {
                    int x = switch (k) {
                        case 1 -> { yield return 5; yield 7; }
                        default -> 0;
                    };
                    yield return x;
                }

                public async Flow.Publisher<Integer> failing(int ok) {
                    for (int i = 0; i < ok; i++) {
                        yield return i;
                    }
                    throw new IllegalStateException("boom");
                }

                public async Flow.Publisher<Integer> failingAwait() {
                    yield return 1;
                    int x = await failedFuture();
                    yield return x;
                }

                CompletableFuture<Integer> failedFuture() {
                    return CompletableFuture.failedFuture(new java.io.IOException("io"));
                }

                public async Flow.Publisher<String> nullItem() {
                    yield return "a";
                    String s = null;
                    yield return s;
                    yield return "never";
                }

                public async Flow.Publisher<String> early(boolean stop) {
                    yield return "first";
                    if (stop) {
                        return;
                    }
                    yield return "second";
                }

                public async Flow.Publisher<String> controlFlow(int n) {
                    outer:
                    for (int i = 0; i < n; i++) {
                        switch (i % 3) {
                            case 0 -> { yield return "zero" + i; }
                            case 1 -> {
                                if (i > 6) {
                                    break outer;
                                }
                                yield return "one" + i;
                            }
                            default -> {
                                continue outer;
                            }
                        }
                        try {
                            if (i == 4) {
                                throw new RuntimeException("x");
                            }
                        } catch (RuntimeException e) {
                            yield return "caught" + i;
                        }
                    }
                }

                public async Flow.Publisher<String> instance(String suffix) {
                    yield return prefix + suffix;
                    Runnable r = () -> log.add("lambda " + prefix);
                    r.run();
                    yield return this.prefix.toUpperCase();
                }

                public static async <T> Flow.Publisher<List<T>> pairs(T a, T b) {
                    List<T> l = new ArrayList<>();
                    l.add(a);
                    yield return new ArrayList<>(l);
                    l.add(b);
                    yield return new ArrayList<>(l);
                }

                public async CompletableFuture<Long> sum(Flow.Publisher<Integer> source) {
                    long total = 0;
                    for (await Integer i : source) {
                        total += i;
                    }
                    return total;
                }

                public async Flow.Publisher<Integer> doubled(Flow.Publisher<Integer> source) {
                    for (await Integer i : source) {
                        yield return i * 2;
                    }
                }

                public async Flow.Publisher<Integer> takeOne(Flow.Publisher<Integer> source) {
                    for (await Integer i : source) {
                        yield return i;
                        return;
                    }
                }

                public async <T> Flow.Publisher<T> first(Flow.Publisher<T> source) {
                    for (await T item : source) {
                        yield return item;
                        return;
                    }
                }

                public async Flow.Publisher<Integer> lambdaInside() {
                    java.util.function.Supplier<CompletableFuture<Integer>> s = async () -> await v(7);
                    yield return await s.get();
                }

                public async Flow.Publisher<Integer> anonymousInside() {
                    class Inner {
                        async Flow.Publisher<Integer> inner() {
                            yield return 1;
                            yield return 2;
                        }
                    }
                    for (await Integer i : new Inner().inner()) {
                        yield return i + 100;
                    }
                }
            }
            """;

    private static Class<?> streams;

    @BeforeAll
    static void compile() throws Exception {
        streams = Transpile.load("t.Streams", SOURCE);
    }

    private static Object newStreams() throws Exception {
        return streams.getConstructor().newInstance();
    }

    @SuppressWarnings("unchecked")
    private static <T> T call(Object target, String method, Object... args) throws Exception {
        for (var m : streams.getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return (T) m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @SuppressWarnings("unchecked")
    private static List<String> log(Object target) throws Exception {
        return (List<String>) streams.getField("log").get(target);
    }

    /** A subscriber that records every signal, and requests as its constructor says. */
    static class Probe<T> implements Flow.Subscriber<T> {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final CompletableFuture<Void> terminated = new CompletableFuture<>();
        volatile Flow.Subscription subscription;
        /** Items requested on subscription, and again after every item. */
        final long initial;
        final long each;
        /** Cancels at this item, counting from 1; 0 for never. */
        int cancelAt;
        private int items;
        /** Throws from onNext at this item, counting from 1; 0 for never. */
        int throwAt;
        private final java.util.concurrent.locks.ReentrantLock inSignal = new java.util.concurrent.locks.ReentrantLock();

        Probe(long initial, long each) {
            this.initial = initial;
            this.each = each;
        }

        static <T> Probe<T> unbounded() {
            return new Probe<>(Long.MAX_VALUE, 0);
        }

        static <T> Probe<T> oneAtATime() {
            return new Probe<>(1, 1);
        }

        static <T> Probe<T> manual() {
            return new Probe<>(0, 0);
        }

        /** Signals are never concurrent (rule 1.3), though request may be called from inside one. */
        private void signal(String event) {
            assertTrue(inSignal.tryLock(), "concurrent signals: " + event + " after " + events);
            events.add(event);
        }

        private void done() {
            inSignal.unlock();
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            signal("subscribe");
            subscription = s;
            if (initial > 0) {
                s.request(initial);
            }
            done();
        }

        @Override
        public void onNext(T item) {
            signal(String.valueOf(item));
            items++;
            if (throwAt > 0 && items == throwAt) {
                done();
                throw new IllegalStateException("sub" + items);
            }
            if (cancelAt > 0 && items == cancelAt) {
                subscription.cancel();
            } else if (each > 0) {
                subscription.request(each);
            }
            done();
        }

        @Override
        public void onError(Throwable t) {
            signal("error " + t.getClass().getSimpleName() + ": " + t.getMessage());
            terminated.complete(null);
            done();
        }

        @Override
        public void onComplete() {
            signal("complete");
            terminated.complete(null);
            done();
        }

        void await() throws Exception {
            terminated.get(10, TimeUnit.SECONDS);
        }
    }

    // ------------------------------------------------------------------------------------------------------

    @Test
    void callingTheMethodRunsNothing() throws Exception {
        Object s = newStreams();

        Flow.Publisher<Integer> p = call(s, "range", 0, 3);

        assertTrue(log(s).isEmpty());
        p.subscribe(Probe.manual());
        assertTrue(log(s).isEmpty(), "subscribing does not start the body either");
    }

    @Test
    void theBodyStartsAtTheFirstRequestAndSendsOnlyWhatWasRequested() throws Exception {
        Object s = newStreams();
        Probe<Integer> probe = Probe.manual();
        Flow.Publisher<Integer> p = call(s, "range", 5, 9);
        p.subscribe(probe);
        assertEquals(List.of("subscribe"), probe.events);

        probe.subscription.request(1);
        assertEquals(List.of("body 5"), log(s));
        assertEquals(List.of("subscribe", "5"), probe.events);

        probe.subscription.request(2);
        assertEquals(List.of("subscribe", "5", "6", "7"), probe.events);

        probe.subscription.request(5);
        assertEquals(List.of("subscribe", "5", "6", "7", "8", "complete"), probe.events);
    }

    @Test
    void anUnboundedRequestSendsEverything() throws Exception {
        Probe<Integer> probe = Probe.unbounded();
        Flow.Publisher<Integer> p = call(newStreams(), "range", 0, 4);
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "0", "1", "2", "3", "complete"), probe.events);
    }

    @Test
    void demandThatOverflowsStaysUnbounded() throws Exception {
        Probe<Integer> probe = Probe.manual();
        Flow.Publisher<Integer> p = call(newStreams(), "range", 0, 5);
        p.subscribe(probe);
        probe.subscription.request(Long.MAX_VALUE - 1);
        probe.subscription.request(Long.MAX_VALUE - 1);

        assertEquals(List.of("subscribe", "0", "1", "2", "3", "4", "complete"), probe.events);
    }

    @Test
    void requestingFromInsideOnNextRunsInConstantStack() throws Exception {
        CompletableFuture<Void> done = new CompletableFuture<>();
        long[] total = {0};
        Flow.Subscriber<Integer> counting = new Flow.Subscriber<>() {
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
                done.completeExceptionally(t);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        };

        Flow.Publisher<Integer> p = call(newStreams(), "range", 0, 200_000);
        p.subscribe(counting);

        done.get(30, TimeUnit.SECONDS);
        assertEquals(199_999L * 200_000L / 2, total[0]);
    }

    @Test
    void aHundredThousandItemsWithAnUnboundedRequestRunInConstantStack() throws Exception {
        AtomicInteger count = new AtomicInteger();
        CompletableFuture<Void> done = new CompletableFuture<>();
        Flow.Subscriber<Integer> counting = new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Integer item) {
                count.incrementAndGet();
            }

            @Override
            public void onError(Throwable t) {
                done.completeExceptionally(t);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        };

        Flow.Publisher<Integer> p = call(newStreams(), "range", 0, 100_000);
        p.subscribe(counting);

        done.get(30, TimeUnit.SECONDS);
        assertEquals(100_000, count.get());
    }

    @Test
    void eachSubscriberGetsItsOwnRunFromTheStart() throws Exception {
        Flow.Publisher<Integer> p = call(newStreams(), "countdown", 3);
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
    void theSameSubscriberObjectMaySubscribeTwice() throws Exception {
        Flow.Publisher<Integer> p = call(newStreams(), "countdown", 2);
        Probe<Integer> probe = Probe.unbounded();

        p.subscribe(probe);
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "2", "1", "complete", "subscribe", "2", "1", "complete"), probe.events);
    }

    @Test
    void anEmptyBodyCompletesAtTheFirstRequest() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.manual();
        Flow.Publisher<String> p = call(s, "empty");
        p.subscribe(probe);
        assertEquals(List.of("subscribe"), probe.events);
        assertTrue(log(s).isEmpty());

        probe.subscription.request(1);

        assertEquals(List.of("subscribe", "complete"), probe.events);
        assertEquals(List.of("empty body"), log(s));
    }

    @Test
    void returnEndsTheStream() throws Exception {
        Object s = newStreams();
        Probe<String> stopping = Probe.unbounded();
        Probe<String> going = Probe.unbounded();
        Flow.Publisher<String> a = call(s, "early", true);
        Flow.Publisher<String> b = call(s, "early", false);
        a.subscribe(stopping);
        b.subscribe(going);

        assertEquals(List.of("subscribe", "first", "complete"), stopping.events);
        assertEquals(List.of("subscribe", "first", "second", "complete"), going.events);
    }

    @Test
    void anExceptionInTheBodyEndsTheStreamWithAnError() throws Exception {
        Probe<Integer> probe = Probe.unbounded();
        Flow.Publisher<Integer> p = call(newStreams(), "failing", 2);
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "0", "1", "error IllegalStateException: boom"), probe.events);
    }

    @Test
    void aFailedAwaitEndsTheStreamWithTheOriginalException() throws Exception {
        Probe<Integer> probe = Probe.unbounded();
        Flow.Publisher<Integer> p = call(newStreams(), "failingAwait");
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "1", "error IOException: io"), probe.events);
    }

    @Test
    void yieldReturnNullIsANullPointerExceptionInTheBody() throws Exception {
        Probe<String> probe = Probe.unbounded();
        Flow.Publisher<String> p = call(newStreams(), "nullItem");
        p.subscribe(probe);

        assertEquals(3, probe.events.size(), probe.events.toString());
        assertEquals("a", probe.events.get(1));
        assertTrue(probe.events.get(2).startsWith("error NullPointerException"), probe.events.toString());
    }

    @Test
    void aNullSubscriberIsANullPointerException() throws Exception {
        Flow.Publisher<Integer> p = call(newStreams(), "range", 0, 1);

        assertThrows(NullPointerException.class, () -> p.subscribe(null));
    }

    // ------------------------------------------------------------------------------------------------------
    // Cancellation

    @Test
    void cancellingInsideOnNextStopsAtTheYieldAndRunsFinallyOnce() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.unbounded();
        probe.cancelAt = 2;
        Flow.Publisher<String> p = call(s, "guarded");
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "a", "b"), probe.events, "nothing after the cancel");
        assertEquals(List.of("open", "finally"), log(s));
    }

    @Test
    void cancellingWhileTheBodyWaitsForDemandRunsFinallyAtOnce() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.manual();
        Flow.Publisher<String> p = call(s, "guarded");
        p.subscribe(probe);
        probe.subscription.request(1);
        assertEquals(List.of("open"), log(s));

        probe.subscription.cancel();

        assertEquals(List.of("open", "finally"), log(s));
        probe.subscription.cancel();
        probe.subscription.request(5);
        assertEquals(List.of("subscribe", "a"), probe.events);
        assertEquals(List.of("open", "finally"), log(s), "finally ran once");
    }

    @Test
    void cancellingBeforeTheFirstRequestRunsNothing() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.manual();
        Flow.Publisher<String> p = call(s, "guarded");
        p.subscribe(probe);

        probe.subscription.cancel();
        probe.subscription.request(1);

        assertEquals(List.of("subscribe"), probe.events);
        assertTrue(log(s).isEmpty());
    }

    @Test
    void cancellingWhileAwaitingStopsWhenTheAwaitResumes() throws Exception {
        Object s = newStreams();
        CompletableFuture<String> gate = new CompletableFuture<>();
        Probe<String> probe = Probe.unbounded();
        Flow.Publisher<String> p = call(s, "guardedAwait", gate);
        p.subscribe(probe);
        assertEquals(List.of("subscribe", "a"), probe.events);

        probe.subscription.cancel();
        assertTrue(log(s).isEmpty(), "the body is suspended in the await: it stops when that resumes");
        gate.complete("late");

        assertEquals(List.of("finally"), log(s));
        assertEquals(List.of("subscribe", "a"), probe.events, "no signal after the cancel");
    }

    @Test
    void cancellingFromAnotherThreadWhileTheBodyIsParked() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.manual();
        Flow.Publisher<String> p = call(s, "guarded");
        p.subscribe(probe);
        probe.subscription.request(1);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            other.submit(() -> probe.subscription.cancel()).get(5, TimeUnit.SECONDS);
        } finally {
            other.shutdown();
        }

        assertEquals(List.of("open", "finally"), log(s));
        assertEquals(List.of("subscribe", "a"), probe.events);
    }

    @Test
    void aCatchAllAroundYieldReturnDoesNotAbsorbTheCancel() throws Exception {
        Object s = newStreams();
        Probe<Integer> probe = Probe.manual();
        Flow.Publisher<Integer> p = call(s, "catching", 1_000_000);
        p.subscribe(probe);
        probe.subscription.request(1);

        probe.subscription.cancel();

        assertEquals(List.of("end"), log(s), "the body stopped at once, without entering a catch clause");
        assertEquals(List.of("subscribe", "0"), probe.events);
    }

    @Test
    void aCancelWhileAwaitingIsNotAbsorbedByACatchAllAroundTheAwait() throws Exception {
        Object s = newStreams();
        CompletableFuture<Integer> gate = new CompletableFuture<>();
        Probe<Integer> probe = Probe.manual();
        Flow.Publisher<Integer> p = call(s, "catchingAwait", gate, 1_000_000);
        p.subscribe(probe);
        probe.subscription.request(1);
        probe.subscription.cancel();
        gate.complete(1);

        assertEquals(List.of("end"), log(s));
        assertEquals(List.of("subscribe"), probe.events);
    }

    @Test
    void aSubscriberThatThrowsFromOnNextStopsTheBodyWithoutShowingItTheException() throws Exception {
        Object s = newStreams();
        Probe<Integer> probe = Probe.unbounded();
        probe.throwAt = 1;
        Flow.Publisher<Integer> p = call(s, "catching", 10);
        p.subscribe(probe);

        assertEquals(List.of("end"), log(s), "the body saw no exception");
        assertEquals(List.of("subscribe", "0"), probe.events, "nothing is signalled afterwards");
    }

    @Test
    void aSubscriberThatThrowsFromOnNextOnAResumeStopsTheBodyTheSameWay() throws Exception {
        Object s = newStreams();
        Probe<Integer> probe = Probe.manual();
        probe.throwAt = 2;
        Flow.Publisher<Integer> p = call(s, "catching", 10);
        p.subscribe(probe);
        probe.subscription.request(1);
        probe.subscription.request(1);

        assertEquals(List.of("end"), log(s));
        assertEquals(List.of("subscribe", "0", "1"), probe.events);
    }

    @Test
    void aYieldReturnInASwitchExpressionRuleBlockIsAStreamStatement() throws Exception {
        Probe<Integer> one = Probe.unbounded();
        ((Flow.Publisher<Integer>) call(newStreams(), "inSwitch", 1)).subscribe(one);
        one.await();
        assertEquals(List.of("subscribe", "5", "7", "complete"), one.events);

        Probe<Integer> other = Probe.unbounded();
        ((Flow.Publisher<Integer>) call(newStreams(), "inSwitch", 2)).subscribe(other);
        other.await();
        assertEquals(List.of("subscribe", "0", "complete"), other.events);
    }

    // ------------------------------------------------------------------------------------------------------
    // Invalid requests (Reactive Streams rule 3.9)

    @Test
    void aRequestOfZeroBeforeTheStartSignalsIllegalArgumentException() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.manual();
        Flow.Publisher<String> p = call(s, "guarded");
        p.subscribe(probe);

        probe.subscription.request(0);

        assertEquals(2, probe.events.size());
        assertTrue(probe.events.get(1).startsWith("error IllegalArgumentException"), probe.events.toString());
        assertTrue(log(s).isEmpty());
        probe.subscription.request(1);
        assertEquals(2, probe.events.size());
    }

    @Test
    void aNegativeRequestWhileTheBodyIsParkedStopsTheBodyAndSignalsTheError() throws Exception {
        Object s = newStreams();
        Probe<String> probe = Probe.manual();
        Flow.Publisher<String> p = call(s, "guarded");
        p.subscribe(probe);
        probe.subscription.request(1);

        probe.subscription.request(-3);

        assertEquals(3, probe.events.size(), probe.events.toString());
        assertEquals("a", probe.events.get(1));
        assertTrue(probe.events.get(2).startsWith("error IllegalArgumentException"), probe.events.toString());
        assertEquals(List.of("open", "finally"), log(s));
    }

    // ------------------------------------------------------------------------------------------------------
    // Control flow, parameters, other bodies

    @Test
    void awaitsAndYieldsInterleaveWithFuturesThatAreCompleteOrCompleteLater() throws Exception {
        for (boolean delayed : new boolean[] {false, true}) {
            Object s = newStreams();
            streams.getField("delayed").set(s, delayed);
            Probe<Integer> probe = Probe.oneAtATime();
            Flow.Publisher<Integer> p = call(s, "awaited", 2);
            p.subscribe(probe);
            probe.await();

            assertEquals(List.of("subscribe", "10", "2", "20", "3", "complete"), probe.events, "delayed=" + delayed);
            assertEquals(List.of("v:1", "v:1", "v:2", "v:2", "done"), log(s), "delayed=" + delayed);
        }
    }

    @Test
    void controlFlowAroundYieldReturn() throws Exception {
        Probe<String> probe = Probe.unbounded();
        Flow.Publisher<String> p = call(newStreams(), "controlFlow", 12);
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "zero0", "one1", "zero3", "one4", "caught4", "zero6", "complete"),
                probe.events);
    }

    @Test
    void instanceMembersAndLambdasOfTheBody() throws Exception {
        Object s = streams.getConstructor(String.class).newInstance("q");
        Probe<String> probe = Probe.unbounded();
        Flow.Publisher<String> p = call(s, "instance", "!");
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "q!", "Q", "complete"), probe.events);
        assertEquals(List.of("lambda q"), log(s));
    }

    @Test
    void aGenericStaticStreamMethod() throws Exception {
        Probe<List<String>> probe = Probe.unbounded();
        Flow.Publisher<List<String>> p = call(null, "pairs", "x", "y");
        p.subscribe(probe);

        assertEquals(List.of("subscribe", "[x]", "[x, y]", "complete"), probe.events);
    }

    @Test
    void anAsyncLambdaAndAnAnonymousClassInsideAStream() throws Exception {
        Object s = newStreams();
        Probe<Integer> a = Probe.unbounded();
        Flow.Publisher<Integer> pa = call(s, "lambdaInside");
        pa.subscribe(a);
        assertEquals(List.of("subscribe", "7", "complete"), a.events);

        Probe<Integer> b = Probe.unbounded();
        Flow.Publisher<Integer> pb = call(s, "anonymousInside");
        pb.subscribe(b);
        assertEquals(List.of("subscribe", "101", "102", "complete"), b.events);
    }

    // ------------------------------------------------------------------------------------------------------
    // Streams consumed with for (await ...), and the JDK's publisher

    @Test
    void forAwaitConsumesAStreamThatWasProducedWithYieldReturn() throws Exception {
        Object s = newStreams();

        Flow.Publisher<Integer> thousand = call(s, "range", 0, 1_000);
        Flow.Publisher<Integer> many = call(s, "range", 0, 100_000);
        Flow.Publisher<Integer> hundred = call(s, "range", 0, 100);
        Flow.Publisher<Integer> twice = call(s, "doubled", hundred);
        CompletableFuture<Long> sum = call(s, "sum", thousand);
        CompletableFuture<Long> huge = call(s, "sum", many);
        CompletableFuture<Long> chained = call(s, "sum", twice);

        assertEquals(499_500L, sum.get(10, TimeUnit.SECONDS));
        assertEquals(4_999_950_000L, huge.get(10, TimeUnit.SECONDS));
        assertEquals(9_900L, chained.get(10, TimeUnit.SECONDS));
    }

    @Test
    void leavingTheConsumerLoopCancelsTheProducer() throws Exception {
        Object s = newStreams();
        Probe<Integer> probe = Probe.unbounded();
        Flow.Publisher<Integer> source = call(s, "range", 5, 100);
        Flow.Publisher<Integer> one = call(s, "takeOne", source);
        one.subscribe(probe);

        assertEquals(List.of("subscribe", "5", "complete"), probe.events);

        log(s).clear();
        Probe<String> strings = Probe.unbounded();
        Flow.Publisher<String> guarded = call(s, "guarded");
        Flow.Publisher<String> firstString = call(s, "first", guarded);
        firstString.subscribe(strings);
        assertEquals(List.of("subscribe", "a", "complete"), strings.events);
        assertEquals(List.of("open", "finally"), log(s), "the producer was cancelled, and ran its finally block");
    }

    @Test
    void aStreamRelaysASubmissionPublisher() throws Exception {
        Object s = newStreams();
        try (SubmissionPublisher<Integer> source = new SubmissionPublisher<>(Runnable::run, 16)) {
            Probe<Integer> probe = Probe.oneAtATime();
            Flow.Publisher<Integer> doubled = call(s, "doubled", source);
            doubled.subscribe(probe);
            for (int i = 1; i <= 5; i++) {
                source.submit(i);
            }
            source.close();

            probe.await();
            assertEquals(List.of("subscribe", "2", "4", "6", "8", "10", "complete"), probe.events);
        }
    }

    @Test
    void aSubmissionPublisherConsumesAStream() throws Exception {
        Flow.Publisher<Integer> stream = call(newStreams(), "range", 0, 50);
        List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<Void> done = new CompletableFuture<>();
        try (SubmissionPublisher<Integer> relay = new SubmissionPublisher<>()) {
            relay.consume(received::add).thenRun(() -> done.complete(null));
            stream.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(Integer item) {
                    relay.submit(item);
                }

                @Override
                public void onError(Throwable t) {
                    done.completeExceptionally(t);
                }

                @Override
                public void onComplete() {
                    relay.close();
                }
            });
            done.get(10, TimeUnit.SECONDS);
        }

        assertEquals(50, received.size());
    }

    // ------------------------------------------------------------------------------------------------------
    // Threads

    @Test
    void requestsFromSeveralThreadsWhileTheBodyAwaits() throws Exception {
        Object s = newStreams();
        streams.getField("delayed").set(s, true);
        Probe<Integer> probe = Probe.manual();
        Flow.Publisher<Integer> p = call(s, "awaited", 100);
        p.subscribe(probe);
        ExecutorService requesters = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<CompletableFuture<?>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    for (int i = 0; i < 50; i++) {
                        probe.subscription.request(1);
                    }
                }, requesters));
            }
            go.countDown();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(10, TimeUnit.SECONDS);
            probe.await();
        } finally {
            requesters.shutdown();
        }

        // 200 items, a request of 200 in all, and the two signals around them
        assertEquals(202, probe.events.size());
        assertEquals("complete", probe.events.get(201));
    }

    @Test
    void concurrentRequestsAndCancelsNeverRunFinallyTwiceOrSignalConcurrently() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 300; round++) {
                Object s = newStreams();
                Probe<String> probe = Probe.manual();
                Flow.Publisher<String> p = call(s, "guarded");
                p.subscribe(probe);
                CompletableFuture<?> a = CompletableFuture.runAsync(() -> {
                    probe.subscription.request(1);
                    probe.subscription.request(1);
                }, pool);
                CompletableFuture<?> b = CompletableFuture.runAsync(() -> probe.subscription.cancel(), pool);
                a.get(5, TimeUnit.SECONDS);
                b.get(5, TimeUnit.SECONDS);

                long finallies = log(s).stream().filter("finally"::equals).count();
                assertTrue(finallies <= 1, "round " + round + " " + log(s));
                assertFalse(probe.events.contains("complete"), probe.events.toString());
                assertTrue(probe.events.size() <= 3, probe.events.toString());
            }
        } finally {
            pool.shutdown();
        }
    }
}

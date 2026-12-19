package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** {@code for (await T x : source)}: consuming a {@code Flow.Publisher} one item at a time. */
class AwaitForTest {

    // ------------------------------------------------------------------------------------------------------
    // Scenarios with a publisher that honors demand, signalling inline or on another thread

    private static final String HEADER = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.CompletionException;
            import java.util.concurrent.Flow;
            import java.util.concurrent.TimeUnit;
            import java.util.concurrent.atomic.AtomicInteger;
            import java.util.concurrent.atomic.AtomicLong;
            import java.util.function.Supplier;

            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;

                void run(Runnable r) {
                    if (delayed) {
                        CompletableFuture.delayedExecutor(1, TimeUnit.MILLISECONDS).execute(r);
                    } else {
                        r.run();
                    }
                }

                /** Items 1..count, then completion or the error; one cancel is logged, however often cancel is called. */
                Flow.Publisher<Integer> pub(int count) {
                    return new Pub(count, null);
                }

                Flow.Publisher<Integer> failing(int count, Throwable error) {
                    return new Pub(count, error);
                }

                final class Pub implements Flow.Publisher<Integer> {
                    private final int count;
                    private final Throwable error;

                    Pub(int count, Throwable error) {
                        this.count = count;
                        this.error = error;
                    }

                    @Override
                    public void subscribe(Flow.Subscriber<? super Integer> s) {
                        Sub sub = new Sub(s);
                        run(() -> s.onSubscribe(sub));
                    }

                    final class Sub implements Flow.Subscription {
                        private final Flow.Subscriber<? super Integer> s;
                        private final AtomicLong demand = new AtomicLong();
                        private final AtomicInteger wip = new AtomicInteger();
                        private final AtomicInteger cancels = new AtomicInteger();
                        private volatile boolean terminated;
                        private int next;

                        Sub(Flow.Subscriber<? super Integer> s) {
                            this.s = s;
                        }

                        @Override
                        public void request(long n) {
                            demand.addAndGet(n);
                            run(this::drain);
                        }

                        @Override
                        public void cancel() {
                            if (cancels.getAndIncrement() == 0) {
                                log.add("cancel");
                            }
                        }

                        private void drain() {
                            if (wip.getAndIncrement() != 0) {
                                return;
                            }
                            do {
                                while (demand.get() > 0 && cancels.get() == 0 && next < count) {
                                    demand.decrementAndGet();
                                    s.onNext(++next);
                                }
                                if (cancels.get() == 0 && next == count && !terminated) {
                                    terminated = true;
                                    if (error != null) {
                                        s.onError(error);
                                    } else {
                                        s.onComplete();
                                    }
                                }
                            } while (wip.decrementAndGet() != 0);
                        }
                    }
                }

                <T> CompletableFuture<T> v(T value) {
                    log.add("v:" + value);
                    CompletableFuture<T> f = new CompletableFuture<>();
                    run(() -> f.complete(value));
                    return f;
                }

                CompletableFuture<Flow.Publisher<Integer>> open(int count) {
                    log.add("open");
                    return v(pub(count));
                }

            """;

    private static final Map<String, String> SCENARIOS = new LinkedHashMap<>();
    private static final Map<String, String> EXPECTED = new LinkedHashMap<>();

    private static void scenario(String name, String body, String expected) {
        SCENARIOS.put(name, body);
        EXPECTED.put(name, expected);
    }

    static {
        scenario("items", """
                for (await Integer i : pub(3)) {
                    log.add("i" + i);
                }
                return "done";
                """, "[i1, i2, i3] => returned done");
        scenario("emptyPublisher", """
                for (await Integer i : pub(0)) {
                    log.add("i" + i);
                }
                return "done";
                """, "[] => returned done");
        scenario("errorAfterItems", """
                try {
                    for (await Integer i : failing(2, new IllegalStateException("boom"))) {
                        log.add("i" + i);
                    }
                    return "no";
                } catch (IllegalStateException e) {
                    log.add("caught " + e.getMessage());
                    return "x";
                } finally {
                    log.add("finally");
                }
                """, "[i1, i2, caught boom, finally] => returned x");
        scenario("errorIsUnwrapped", """
                try {
                    for (await Integer i : failing(0, new CompletionException(new IllegalStateException("inner")))) {
                        log.add("i" + i);
                    }
                    return "no";
                } catch (IllegalStateException e) {
                    return e.getMessage();
                }
                """, "[] => returned inner");
        scenario("breakCancels", """
                for (await Integer i : pub(5)) {
                    log.add("i" + i);
                    if (i == 2) {
                        break;
                    }
                }
                log.add("after");
                return "x";
                """, "[i1, i2, cancel, after] => returned x");
        scenario("returnCancels", """
                for (await Integer i : pub(5)) {
                    log.add("i" + i);
                    if (i == 2) {
                        return "r" + i;
                    }
                }
                return "no";
                """, "[i1, i2, cancel] => returned r2");
        scenario("exceptionCancelsBeforeTheCatch", """
                try {
                    for (await Integer i : pub(5)) {
                        log.add("i" + i);
                        if (i == 2) {
                            throw new IllegalStateException("stop");
                        }
                    }
                } catch (IllegalStateException e) {
                    log.add("caught " + e.getMessage());
                }
                return "y";
                """, "[i1, i2, cancel, caught stop] => returned y");
        scenario("cancelsBeforeAFinallyAroundTheLoop", """
                try {
                    for (await Integer i : pub(3)) {
                        log.add("i" + i);
                        break;
                    }
                } finally {
                    log.add("fin");
                }
                return "z";
                """, "[i1, cancel, fin] => returned z");
        scenario("continueDoesNotCancel", """
                for (await Integer i : pub(4)) {
                    if (i % 2 == 0) {
                        continue;
                    }
                    log.add("i" + i);
                }
                return "c";
                """, "[i1, i3] => returned c");
        scenario("finallyInsideTheBody", """
                for (await Integer i : pub(2)) {
                    try {
                        log.add("i" + i);
                        if (i == 1) {
                            continue;
                        }
                    } finally {
                        log.add("f" + i);
                    }
                }
                return "f";
                """, "[i1, f1, i2, f2] => returned f");
        scenario("awaitInTheBody", """
                for (await Integer i : pub(3)) {
                    int w = await v(i * 10);
                    log.add("w" + w);
                }
                return "a";
                """, "[v:10, w10, v:20, w20, v:30, w30] => returned a");
        scenario("breakAfterAnAwaitInTheBody", """
                for (await Integer i : pub(3)) {
                    log.add("w" + await v(i));
                    if (i == 2) {
                        break;
                    }
                }
                return "a";
                """, "[v:1, w1, v:2, w2, cancel] => returned a");
        scenario("nestedLoops", """
                for (await Integer i : pub(2)) {
                    for (await Integer j : pub(2)) {
                        log.add(i + "" + j);
                    }
                }
                return "n";
                """, "[11, 12, 21, 22] => returned n");
        scenario("labeledJumpsCancelEveryLoopTheyLeave", """
                outer:
                for (await Integer i : pub(3)) {
                    for (await Integer j : pub(3)) {
                        log.add(i + "" + j);
                        if (j == 2) {
                            continue outer;
                        }
                        if (i == 2) {
                            break outer;
                        }
                    }
                }
                return "l";
                """, "[11, 12, cancel, 21, cancel, cancel] => returned l");
        scenario("loopRunsAgain", """
                for (int r = 0; r < 3; r++) {
                    for (await Integer i : pub(2)) {
                        log.add(r + ":" + i);
                    }
                }
                return "r";
                """, "[0:1, 0:2, 1:1, 1:2, 2:1, 2:2] => returned r");
        scenario("variableForms", """
                long sum = 0;
                for (await long l : pub(3)) {
                    sum += l;
                }
                for (await final var f : pub(2)) {
                    log.add("f" + f);
                }
                Flow.Publisher<? extends Number> wide = pub(2);
                for (await Number n : wide) {
                    log.add("n" + n);
                }
                for (await Object o : pub(1)) {
                    log.add("o" + o);
                }
                return "sum " + sum;
                """, "[f1, f2, n1, n2, o1] => returned sum 6");
        scenario("sourceWithAnAwait", """
                for (await Integer i : await open(2)) {
                    log.add("i" + i);
                }
                return "s";
                """, "[open, v:t.Case$Pub@, i1, i2] => returned s");
        scenario("nullSource", """
                Flow.Publisher<Integer> none = null;
                try {
                    for (await Integer i : none) {
                        log.add("i" + i);
                    }
                    return "no";
                } catch (NullPointerException e) {
                    return "npe";
                }
                """, "[] => returned npe");
        scenario("insideAnAsyncLambda", """
                Supplier<CompletableFuture<String>> s = async () -> {
                    String r = "";
                    for (await Integer i : pub(3)) {
                        r += i;
                    }
                    return r;
                };
                return await s.get();
                """, "[] => returned 123");
        scenario("inSwitchAndTernary", """
                int total = 0;
                for (await Integer i : pub(3)) {
                    total += switch (i) {
                        case 1 -> await v(10);
                        case 2 -> 20;
                        default -> i > 2 ? await v(30) : 0;
                    };
                }
                return "t" + total;
                """, "[v:10, v:30] => returned t60");
    }

    private static Class<?> asyncClass;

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
        if (asyncClass == null) {
            asyncClass = Transpile.load("t.Case", sourceText());
        }
    }

    /** The default {@code toString} of the publisher carries an identity hash: the log is compared without it. */
    private static String normalized(String outcome) {
        return outcome.replaceAll("@[0-9a-f]+", "@");
    }

    @TestFactory
    Stream<DynamicTest> scenariosDoTheSameWithInlineAndLaterSignals() {
        return SCENARIOS.keySet().stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            compile();
            String expected = EXPECTED.get(name);
            assertEquals(expected, normalized(EquivalenceTest.outcome(asyncClass, name, false)),
                    "signalled inside request");
            assertEquals(expected, normalized(EquivalenceTest.outcome(asyncClass, name, true)),
                    "signalled on another thread");
        }));
    }

    // ------------------------------------------------------------------------------------------------------
    // Hand-driven publishers: protocol details that no well-behaved publisher shows

    private static final String DRIVEN = """
            package t;

            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Flow;

            public class Driven {
                public async CompletableFuture<String> collect(Flow.Publisher<String> source, List<String> log) {
                    try {
                        for (await String s : source) {
                            log.add("item " + s);
                        }
                        log.add("end");
                        return "completed";
                    } catch (RuntimeException e) {
                        log.add("error " + e.getClass().getSimpleName() + ": " + e.getMessage());
                        return "failed";
                    }
                }

public async CompletableFuture<String> hooked(Flow.Publisher<String> source, List<String> log,
                                              Runnable hook) {
    try {
        for (await String s : source) {
            log.add("item " + s);
            hook.run();
        }
        log.add("end");
        return "completed";
    } catch (RuntimeException e) {
        log.add("error " + e.getClass().getSimpleName() + ": " + e.getMessage());
        return "failed";
    }
}

public async CompletableFuture<Integer> count(Flow.Publisher<Integer> source) {
                    int n = 0;
                    for (await Integer i : source) {
                        n += i;
                    }
                    return n;
                }

                public async CompletableFuture<Integer> firstTwo(Flow.Publisher<Integer> source) {
                    int n = 0;
                    for (await Integer i : source) {
                        n += i;
                        if (i >= 2) {
                            break;
                        }
                    }
                    return n;
                }

                public async(cancellable) CompletableFuture<String> cancellable(Flow.Publisher<String> source,
                                                                                  List<String> log) {
                    for (await String s : source) {
                        log.add("item " + s);
                    }
                    return "done";
                }
            }
            """;

    /** A publisher that the test drives: nothing is signalled before the test says so. */
    private static final class Manual implements Flow.Publisher<Object>, Flow.Subscription {
        Flow.Subscriber<? super Object> subscriber;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger cancels = new AtomicInteger();

        @Override
        public void subscribe(Flow.Subscriber<? super Object> s) {
            subscriber = s;
        }

        @Override
        public void request(long n) {
            requests.addAndGet((int) n);
        }

        @Override
        public void cancel() {
            cancels.incrementAndGet();
        }

        void start() {
            subscriber.onSubscribe(this);
        }
    }

    private static Object driven() throws Exception {
        return Transpile.load("t.Driven", DRIVEN).getConstructor().newInstance();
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

    @Test
    void oneItemIsRequestedAtATimeAndOnlyAfterTheBodyHasFinished() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "collect", pub, log);

        assertEquals(0, pub.requests.get(), "nothing is requested before onSubscribe");
        pub.start();
        assertEquals(1, pub.requests.get());
        pub.subscriber.onNext("a");
        assertEquals(2, pub.requests.get());
        pub.subscriber.onNext("b");
        pub.subscriber.onComplete();

        assertEquals("completed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("item a", "item b", "end"), log);
        assertEquals(3, pub.requests.get());
        assertEquals(0, pub.cancels.get(), "a completed stream is not cancelled");
    }

    @Test
    void completionWithoutARequestEndsTheLoop() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "collect", pub, log);

        pub.start();
        pub.subscriber.onComplete();

        assertEquals("completed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("end"), log);
        assertEquals(0, pub.cancels.get());
    }

    @Test
    void errorBeforeAnyItemIsThrownAtTheLoop() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "collect", pub, log);

        pub.start();
        pub.subscriber.onError(new IllegalArgumentException("bad"));

        assertEquals("failed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("error IllegalArgumentException: bad"), log);
        assertEquals(0, pub.cancels.get());
    }

    @Test
    void anErrorThatIsNotCaughtFailsTheResult() throws Exception {
        Manual pub = new Manual();
        CompletableFuture<Integer> r = call(driven(), "count", pub);

        pub.start();
        pub.subscriber.onError(new java.io.IOException("io"));

        ExecutionException e = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                () -> r.get(5, TimeUnit.SECONDS));
        assertEquals("io", e.getCause().getMessage());
    }

    @Test
    void signalsAfterTheEndAreIgnored() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "collect", pub, log);

        pub.start();
        pub.subscriber.onNext("a");
        pub.subscriber.onComplete();
        pub.subscriber.onNext("late");
        pub.subscriber.onError(new IllegalStateException("late"));
        pub.subscriber.onComplete();

        assertEquals("completed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("item a", "end"), log);
        assertEquals(0, pub.cancels.get());
    }

    @Test
    void anItemThatWasNotRequestedCancelsAndFailsTheLoopAtItsNextRequest() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "hooked", pub, log, (Runnable) () -> pub.subscriber.onNext("extra"));

        pub.start();
        pub.subscriber.onNext("a");

        assertEquals("failed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("item a", "error IllegalStateException: The publisher signalled without a request"), log);
        assertEquals(1, pub.cancels.get(), "cancelled once, when the violation was found");
    }

    @Test
    void completionDuringTheBodyEndsTheLoopAtTheNextRequest() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "hooked", pub, log, (Runnable) () -> pub.subscriber.onComplete());

        pub.start();
        pub.subscriber.onNext("a");

        assertEquals("completed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("item a", "end"), log);
        assertEquals(1, pub.requests.get(), "nothing is requested from a stream that has ended");
        assertEquals(0, pub.cancels.get());
    }

    @Test
    void aNullItemCancelsAndFailsTheLoopWithNullPointerException() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "collect", pub, log);

        pub.start();
        pub.subscriber.onNext(null);

        assertEquals("failed", r.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("error NullPointerException: onNext(null)"), log);
        assertEquals(1, pub.cancels.get());
    }

    @Test
    void breakCancelsOnceAndLaterSignalsAreIgnored() throws Exception {
        Manual pub = new Manual();
        CompletableFuture<Integer> r = call(driven(), "firstTwo", pub);

        pub.start();
        pub.subscriber.onNext(1);
        pub.subscriber.onNext(2);

        assertEquals(3, r.get(5, TimeUnit.SECONDS));
        assertEquals(1, pub.cancels.get());
        pub.subscriber.onNext(3);
        pub.subscriber.onComplete();
        assertEquals(1, pub.cancels.get());
    }

    @Test
    void aSecondOnSubscribeIsCancelled() throws Exception {
        Manual pub = new Manual();
        Manual other = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "collect", pub, log);

        pub.start();
        pub.subscriber.onSubscribe(other);

        assertEquals(1, other.cancels.get());
        assertEquals(0, pub.cancels.get());
        pub.subscriber.onComplete();
        assertEquals("completed", r.get(5, TimeUnit.SECONDS));
    }

    @Test
    void cancellingTheResultOfACancellableMethodStopsTheLoopAndCancelsTheSubscription() throws Exception {
        Manual pub = new Manual();
        List<String> log = new ArrayList<>();
        CompletableFuture<String> r = call(driven(), "cancellable", pub, log);

        pub.start();
        pub.subscriber.onNext("a");
        r.cancel(false);
        pub.subscriber.onNext("b");

        assertTrue(r.isCancelled());
        assertEquals(List.of("item a"), log, "the body does not run after the cancellation");
        assertEquals(1, pub.cancels.get());
    }

    // ------------------------------------------------------------------------------------------------------
    // Stack depth, and real publishers

    private static final String SUMS = """
            package t;

            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Flow;

            public class Sums {
                public async CompletableFuture<Long> sum(Flow.Publisher<Integer> source) {
                    long total = 0;
                    for (await Integer i : source) {
                        total += i;
                    }
                    return total;
                }

                public async CompletableFuture<Long> sumUntil(Flow.Publisher<Integer> source, int limit) {
                    long total = 0;
                    for (await Integer i : source) {
                        total += i;
                        if (total > limit) {
                            break;
                        }
                    }
                    return total;
                }
            }
            """;

    /** A correct publisher that signals inside {@code request}, with the usual guard against recursion. */
    private static final class Counting implements Flow.Publisher<Integer> {
        final int count;
        final AtomicInteger cancels = new AtomicInteger();

        Counting(int count) {
            this.count = count;
        }

        @Override
        public void subscribe(Flow.Subscriber<? super Integer> s) {
            s.onSubscribe(new Flow.Subscription() {
                private long demand;
                private boolean draining;
                private int next;
                private boolean cancelled;

                @Override
                public void request(long n) {
                    demand += n;
                    if (draining) {
                        return;
                    }
                    draining = true;
                    while (demand > 0 && !cancelled && next < count) {
                        demand--;
                        s.onNext(++next);
                    }
                    draining = false;
                    if (!cancelled && next == count) {
                        s.onComplete();
                    }
                }

                @Override
                public void cancel() {
                    cancelled = true;
                    cancels.incrementAndGet();
                }
            });
        }
    }

    @Test
    void aHundredThousandSynchronousItemsRunInConstantStack() throws Exception {
        Object sums = Transpile.load("t.Sums", SUMS).getConstructor().newInstance();
        Counting pub = new Counting(100_000);

        CompletableFuture<Long> r = call(sums, "sum", pub);

        assertEquals(5_000_050_000L, r.get(30, TimeUnit.SECONDS));
        assertEquals(0, pub.cancels.get());
    }

    @Test
    void breakingOutOfASynchronousStreamCancelsOnce() throws Exception {
        Object sums = Transpile.load("t.Sums", SUMS).getConstructor().newInstance();
        Counting pub = new Counting(1_000_000);

        CompletableFuture<Long> r = call(sums, "sumUntil", pub, 10_000);

        assertEquals(10_011L, r.get(30, TimeUnit.SECONDS));
        assertEquals(1, pub.cancels.get());
    }

    @Test
    void submissionPublisherWithADirectExecutor() throws Exception {
        Object sums = Transpile.load("t.Sums", SUMS).getConstructor().newInstance();
        try (SubmissionPublisher<Integer> pub = new SubmissionPublisher<>(Runnable::run, 16)) {
            CompletableFuture<Long> r = call(sums, "sum", pub);
            assertEquals(1, pub.getNumberOfSubscribers());
            for (int i = 1; i <= 1_000; i++) {
                pub.submit(i);
            }
            pub.close();

            assertEquals(500_500L, r.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void submissionPublisherOnAnotherThread() throws Exception {
        Object sums = Transpile.load("t.Sums", SUMS).getConstructor().newInstance();
        try (SubmissionPublisher<Integer> pub = new SubmissionPublisher<>()) {
            CompletableFuture<Long> r = call(sums, "sum", pub);
            for (int i = 1; i <= 2_000; i++) {
                pub.submit(i);
            }
            pub.close();

            assertEquals(2_001_000L, r.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void breakingOutOfASubmissionPublisherCancelsTheSubscription() throws Exception {
        Object sums = Transpile.load("t.Sums", SUMS).getConstructor().newInstance();
        try (SubmissionPublisher<Integer> pub = new SubmissionPublisher<>(Runnable::run, 16)) {
            CompletableFuture<Long> r = call(sums, "sumUntil", pub, 5);
            for (int i = 1; i <= 3; i++) {
                pub.submit(i);
            }

            assertEquals(6L, r.get(10, TimeUnit.SECONDS));
            assertEquals(0, pub.getNumberOfSubscribers(), "the subscription is cancelled");
        }
    }
}

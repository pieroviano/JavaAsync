package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/**
 * An async lambda without a value, in a generic or overloaded call, is attributed as a {@code CompletableFuture<Void>}
 * as before the lambdas that produce streams: those only change the attribution if it has errors.
 */
class AsyncLambdaInferenceTest {

    private static final String SOURCE = """
            package t;

            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Flow;
            import java.util.function.Supplier;

            public class Inf {
                interface Gen<X> {
                    Flow.Publisher<X> make();
                }

                static <T> T run(Supplier<T> s) {
                    return s.get();
                }

                static String m(Supplier<CompletableFuture<Void>> s) {
                    return "cf";
                }

                static String m(Gen<Integer> s) {
                    return "pub";
                }

                public static boolean memberOfTheResult(CompletableFuture<String> f) {
                    run(async () -> { f.getNow("x"); await f; }).join();
                    return true;
                }

                public static String overloaded(CompletableFuture<String> f) {
                    return m(async () -> { await f; });
                }
            }
            """;

    @Test
    void aGenericCallKeepsTheFutureTypeOfALambdaWithoutValue() throws Exception {
        Class<?> c = Transpile.load("t.Inf", SOURCE);
        Object r = c.getMethod("memberOfTheResult", CompletableFuture.class)
                .invoke(null, CompletableFuture.completedFuture("v"));
        assertEquals(true, r);
    }

    @Test
    void anOverloadWithAFutureAndAPublisherResolvesToTheFuture() throws Exception {
        Class<?> c = Transpile.load("t.Inf", SOURCE);
        assertEquals("cf", c.getMethod("overloaded", CompletableFuture.class)
                .invoke(null, CompletableFuture.completedFuture("v")));
    }
}

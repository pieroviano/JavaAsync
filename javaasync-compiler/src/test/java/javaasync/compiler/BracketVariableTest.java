package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/** Local variables declared with brackets after the name ({@code int x[]}) live in the frame like any other. */
class BracketVariableTest {

    private static final String SOURCE = """
            package t;

            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.Flow;

            public class Brackets {
                static async CompletableFuture<Integer> inner(int v) {
                    return v;
                }

                public async CompletableFuture<Integer> local() {
                    int a[] = {1, 2};
                    int m[][] = {{3}, {4}};
                    await inner(0);
                    return a[1] + m[1][0];
                }

                public async CompletableFuture<Integer> eachWithAwait(List<int[]> list) {
                    int sum = 0;
                    for (int x[] : list) {
                        await inner(0);
                        sum += x[0];
                    }
                    return sum;
                }

                public async CompletableFuture<Integer> eachAwaited(Flow.Publisher<int[]> source) {
                    int sum = 0;
                    for (await int x[] : source) {
                        sum += x[0] + x.length;
                    }
                    return sum;
                }
            }
            """;

    private static Object call(Object target, String method, Object... args) throws Exception {
        for (var m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return ((CompletableFuture<?>) m.invoke(target, args)).get(5, TimeUnit.SECONDS);
            }
        }
        throw new NoSuchMethodException(method);
    }

    @Test
    void bracketsAfterTheNameAreHoisted() throws Exception {
        Object o = Transpile.load("t.Brackets", SOURCE).getConstructor().newInstance();
        assertEquals(6, call(o, "local"));
        assertEquals(3, call(o, "eachWithAwait", List.of(new int[] {1}, new int[] {2})));
        try (SubmissionPublisher<int[]> pub = new SubmissionPublisher<>()) {
            @SuppressWarnings("unchecked")
            CompletableFuture<Integer> r = (CompletableFuture<Integer>) o.getClass()
                    .getMethod("eachAwaited", java.util.concurrent.Flow.Publisher.class).invoke(o, pub);
            while (pub.getNumberOfSubscribers() == 0) {
                Thread.sleep(1);
            }
            pub.submit(new int[] {5});
            pub.submit(new int[] {7, 8});
            pub.close();
            assertEquals(5 + 1 + 7 + 2, r.get(5, TimeUnit.SECONDS));
        }
    }
}

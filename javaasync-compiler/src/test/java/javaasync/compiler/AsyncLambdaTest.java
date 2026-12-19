package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Async lambdas: each scenario is a method of one class that creates and calls them. It runs with futures that are
 * already complete and with futures completed later on another thread, and must log and return what is expected.
 */
class AsyncLambdaTest {

    private static final String HEADER = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.TimeUnit;
            import java.util.function.BiFunction;
            import java.util.function.Function;
            import java.util.function.Supplier;

            @SuppressWarnings({"fallthrough", "try"})
            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;
                String name = "case";

                interface AsyncOp {
                    CompletableFuture<String> run(String input);
                }

                String t(String s) {
                    log.add(s);
                    return s;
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

                static <R> CompletableFuture<R> run(Supplier<CompletableFuture<R>> s) {
                    return s.get();
                }

                static int async(int x) {
                    return x * 2;
                }

                Supplier<CompletableFuture<String>> initialized = async () -> await v(name) + "!";

    static final Function<Integer, CompletableFuture<Integer>> DOUBLE = async x -> x * 2;

    final Supplier<CompletableFuture<String>> fromInitializer;

    {
        fromInitializer = async () -> {
            String a = await v("i");
            return a + a;
        };
    }

    <T> CompletableFuture<T> wrap(T value) {
        Function<T, CompletableFuture<T>> f = async y -> {
            T copy = await v(y);
            return copy;
        };
        return f.apply(value);
    }

    static String join(Supplier<CompletableFuture<String>> a, Supplier<CompletableFuture<String>> b) {
        return a.get().join() + b.get().join();
    }

            """;

    /** The text of the scenario methods, and the log and result each must have. */
    private record Scenario(String source, String expected) {
    }

    private static final Map<String, Scenario> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String expected, String source) {
        SCENARIOS.put(name, new Scenario(source, expected));
    }

    static {
        scenario("expressionBody", "[v:10] => returned 15", """
                public async CompletableFuture<String> expressionBody() {
                    Function<Integer, CompletableFuture<Integer>> f = async x -> x + await v(10);
                    return (await f.apply(5)).toString();
                }
                """);
        scenario("blockBodyWithLoopAndTry", "[v:0, v:1, fail:x, v:2] => returned 0;1!;2;", """
                public CompletableFuture<String> blockBodyWithLoopAndTry() {
                    Supplier<CompletableFuture<String>> s = async () -> {
                        String r = "";
                        for (int i = 0; i < 3; i++) {
                            try {
                                r += await v(i);
                                if (i == 1) {
                                    await fail("x");
                                }
                            } catch (IllegalStateException e) {
                                r += "!";
                            } finally {
                                r += ";";
                            }
                        }
                        return r;
                    };
                    return s.get();
                }
                """);
        scenario("captureFromEnclosingMethod", "[v:p, v:!] => returned pa3!p", """
                public async CompletableFuture<String> captureFromEnclosingMethod() {
                    String prefix = await v("p");
                    int k = 3;
                    Function<String, CompletableFuture<String>> f = async s -> prefix + s + k + await v("!");
                    String a = await f.apply("a");
                    return a + prefix;
                }
                """);
        scenario("captureTakesTheValueWhereTheLambdaIsCreated", "[v:0, v:2, v:4, v:x, v:x, v:x] => returned j0xj2xj4x",
                """
                public async CompletableFuture<String> captureTakesTheValueWhereTheLambdaIsCreated() {
                    List<Supplier<CompletableFuture<String>>> list = new ArrayList<>();
                    for (int i = 0; i < 3; i++) {
                        int j = await v(i * 2);
                        list.add(async () -> "j" + j + await v("x"));
                    }
                    String r = "";
                    for (Supplier<CompletableFuture<String>> s : list) {
                        r += await s.get();
                    }
                    return r;
                }
                """);
        scenario("nestedAsyncLambda", "[v:100, v:1000] => returned 1103", """
                public async CompletableFuture<String> nestedAsyncLambda() {
                    Function<Integer, CompletableFuture<Integer>> outer = async a -> {
                        Function<Integer, CompletableFuture<Integer>> inner = async b -> a + b + await v(100);
                        int r = await inner.apply(a * 2);
                        return r + await v(1000);
                    };
                    return "" + await outer.apply(1);
                }
                """);
        scenario("nestedLambdaCapturesBothLevels", "[v:1, v:2, v:3] => returned 1/2/3/x", """
                public async CompletableFuture<String> nestedLambdaCapturesBothLevels() {
                    String m = await v("1");
                    Supplier<CompletableFuture<String>> outer = async () -> {
                        String o = await v("2");
                        Supplier<CompletableFuture<String>> inner = async () -> m + "/" + o + "/" + await v("3") + "/x";
                        return await inner.get();
                    };
                    return await outer.get();
                }
                """);
        scenario("voidResult", "[start, v:1, end, v:2] => returned done", """
                public async CompletableFuture<String> voidResult() {
                    Supplier<CompletableFuture<Void>> s = async () -> {
                        log.add("start");
                        await v(1);
                        log.add("end");
                    };
                    await s.get();
                    Function<Boolean, CompletableFuture<Void>> g = async b -> {
                        if (b) {
                            return;
                        }
                        await v(2);
                    };
                    await g.apply(true);
                    await g.apply(false);
                    return "done";
                }
                """);
        scenario("voidResultWithAnExpressionBody", "[v:null, v:7] => returned done", """
                public async CompletableFuture<String> voidResultWithAnExpressionBody() {
                    Supplier<CompletableFuture<Void>> s = async () -> await v((Void) null);
                    Supplier<CompletableFuture<Void>> r = async () -> null;
                    await s.get();
                    await r.get();
                    int x = await v(7);
                    return "done";
                }
                """);
        scenario("exceptionsCompleteTheFuture", "[fail:boom] => returned boom/sync", """
                public async CompletableFuture<String> exceptionsCompleteTheFuture() {
                    Supplier<CompletableFuture<String>> s = async () -> {
                        await fail("boom");
                        return "x";
                    };
                    Supplier<CompletableFuture<String>> thrower = async () -> {
                        throw new IllegalArgumentException("sync");
                    };
                    String r = "";
                    try {
                        await s.get();
                    } catch (IllegalStateException e) {
                        r += e.getMessage();
                    }
                    CompletableFuture<String> f = thrower.get();
                    r += f.isCompletedExceptionally() ? "/sync" : "/none";
                    return r;
                }
                """);
        scenario("targetFromAGenericMethod", "[v:y, v:1] => returned xy/1/true", """
                public async CompletableFuture<String> targetFromAGenericMethod() {
                    String a = await run(async () -> "x" + await v("y"));
                    Integer b = await run(async () -> await v(1));
                    boolean c = (await run(async () -> {
                        return true;
                    }));
                    return a + "/" + b + "/" + c;
                }
                """);
        scenario("parameterForms", "[v:!, v:?, v:#] => returned ab!/xx?/1#", """
                public async CompletableFuture<String> parameterForms() {
                    BiFunction<String, Integer, CompletableFuture<String>> typed =
                            async (String s, Integer n) -> s.repeat(n) + await v("!");
                    BiFunction<String, Integer, CompletableFuture<String>> implicit =
                            async (s, n) -> s.repeat(n) + await v("?");
                    BiFunction<String, Integer, CompletableFuture<String>> inferred =
                            async (var s, var n) -> n + await v("#");
                    return await typed.apply("ab", 1) + "/" + await implicit.apply("x", 2) + "/"
                            + await inferred.apply("", 1);
                }
                """);
        scenario("userDefinedFunctionalInterface", "[v:a] => returned A<a>", """
                public async CompletableFuture<String> userDefinedFunctionalInterface() {
                    AsyncOp op = async s -> "A<" + await v(s) + ">";
                    return await op.run("a");
                }
                """);
        scenario("lambdaInAFieldInitializer", "[v:case] => returned case!", """
                public async CompletableFuture<String> lambdaInAFieldInitializer() {
                    return await initialized.get();
                }
                """);
        scenario("lambdaUsesThisAndFields", "[v:case] => returned case:case", """
                public async CompletableFuture<String> lambdaUsesThisAndFields() {
                    Supplier<CompletableFuture<String>> s = async () -> this.name + ":" + await v(name);
                    return await s.get();
                }
                """);
        scenario("switchAndYieldInsideALambda", "[v:b, v:1] => returned 2", """
                public async CompletableFuture<String> switchAndYieldInsideALambda() {
                    Function<String, CompletableFuture<Integer>> f = async s -> switch (s) {
                        case "a" -> 1;
                        case "b" -> {
                            String x = await v("b");
                            yield x.length() + await v(1) - 1 + 1;
                        }
                        default -> 0;
                    };
                    return "" + await f.apply("b");
                }
                """);
        scenario("ordinaryLambdaAroundAsyncLambda", "[v:a, v:b] => returned a,b", """
                public async CompletableFuture<String> ordinaryLambdaAroundAsyncLambda() {
                    List<CompletableFuture<String>> results = new ArrayList<>();
                    List.of("a", "b").forEach(x -> {
                        Supplier<CompletableFuture<String>> s = async () -> await v(x);
                        results.add(s.get());
                    });
                    String r = "";
                    for (CompletableFuture<String> f : results) {
                        r += (r.isEmpty() ? "" : ",") + await f;
                    }
                    return r;
                }
                """);
        scenario("asyncIsStillAnIdentifier", "[] => returned 8", """
                public async CompletableFuture<String> asyncIsStillAnIdentifier() {
                    int async = 2;
                    int r = async(async(async));
                    return "" + r;
                }
                """);
        scenario("asyncLambdaInsideAnonymousClassInsideAnAsyncMethod", "[v:z, v:z] => returned z/z", """
                public async CompletableFuture<String> asyncLambdaInsideAnonymousClassInsideAnAsyncMethod() {
                    String k = await v("z");
                    Supplier<Supplier<CompletableFuture<String>>> maker = new Supplier<>() {
                        @Override
                        public Supplier<CompletableFuture<String>> get() {
                            return async () -> k + "/" + await v("z");
                        }
                    };
                    return await maker.get().get();
                }
                """);
        scenario("staticFieldInitializerAndInstanceInitializer", "[v:i] => returned 4/ii", """
                public async CompletableFuture<String> staticFieldInitializerAndInstanceInitializer() {
                    return await DOUBLE.apply(2) + "/" + await fromInitializer.get();
                }
                """);
        scenario("typeVariableOfTheEnclosingMethod", "[v:t] => returned t", """
                public async CompletableFuture<String> typeVariableOfTheEnclosingMethod() {
                    return await wrap("t");
                }
                """);
        scenario("twoLambdasInOneStatement", "[v:1, v:2] => returned 12", """
                public CompletableFuture<String> twoLambdasInOneStatement() {
                    return CompletableFuture.completedFuture(join(async () -> "" + await v(1), async () -> "" + await v(2)));
                }
                """);
        scenario("streamMapWithAnAsyncLambda", "[v:a, v:bb] => returned 3", """
                public async CompletableFuture<String> streamMapWithAnAsyncLambda() {
                    List<CompletableFuture<Integer>> sizes = List.of("a", "bb").stream()
                            .map(async u -> (await v(u)).length())
                            .toList();
                    int total = 0;
                    for (CompletableFuture<Integer> f : sizes) {
                        total += await f;
                    }
                    return "" + total;
                }
                """);
        scenario("lambdaInAConditionalAndCast", "[v:false, v:b] => returned b", """
                public async CompletableFuture<String> lambdaInAConditionalAndCast() {
                    boolean flag = await v(false);
                    Supplier<CompletableFuture<String>> s = flag ? async () -> "a" : async () -> await v("b");
                    Function<Integer, CompletableFuture<Integer>> f = (Function<Integer, CompletableFuture<Integer>>) async b -> b + 1;
                    return await s.get();
                }
                """);
        scenario("breakContinueAndFinallyInsideALambda", "[v:0, v:1, v:2] => returned 0.1.|2.", """
                public async CompletableFuture<String> breakContinueAndFinallyInsideALambda() {
                    Supplier<CompletableFuture<String>> s = async () -> {
                        String r = "";
                        outer:
                        for (int i = 0; i < 5; i++) {
                            try {
                                r += await v(i) + ".";
                                if (i == 1) {
                                    continue outer;
                                }
                                if (i == 2) {
                                    break outer;
                                }
                            } finally {
                                if (i == 1) {
                                    r += "|";
                                }
                            }
                        }
                        return r;
                    };
                    return await s.get();
                }
                """);
        scenario("returnFromTryFinallyInsideALambda", "[v:a, v:f] => returned a!", """
                public async CompletableFuture<String> returnFromTryFinallyInsideALambda() {
                    Supplier<CompletableFuture<String>> s = async () -> {
                        try {
                            return await v("a") + "!";
                        } finally {
                            await v("f");
                        }
                    };
                    return await s.get();
                }
                """);
        scenario("sameCaptureNameInTheBodyAndInANestedLambda", "[v:a, a, v:b, b] => returned a/b", """
                public async CompletableFuture<String> sameCaptureNameInTheBodyAndInANestedLambda() {
                    String first;
                    {
                        String x = await v("a");
                        Runnable r = () -> t(x);
                        r.run();
                        first = x;
                    }
                    Supplier<CompletableFuture<String>> s = async () -> {
                        String x = await v("b");
                        Runnable q = () -> t(x);
                        q.run();
                        return x;
                    };
                    return first + "/" + await s.get();
                }
                """);
        scenario("returnAnAsyncLambdaFromAnAsyncMethod", "[v:x] => returned x", """
                public async CompletableFuture<String> returnAnAsyncLambdaFromAnAsyncMethod() {
                    Supplier<CompletableFuture<String>> s = await lambdaInTailPosition();
                    return await s.get();
                }

                async CompletableFuture<Supplier<CompletableFuture<String>>> lambdaInTailPosition() {
                    return async () -> await v("x");
                }
                """);
        scenario("returnAnAsyncLambdaFromAnAsyncLambda", "[v:y] => returned y", """
                public async CompletableFuture<String> returnAnAsyncLambdaFromAnAsyncLambda() {
                    Supplier<CompletableFuture<Supplier<CompletableFuture<String>>>> outer = async () -> {
                        return async () -> await v("y");
                    };
                    Supplier<CompletableFuture<String>> inner = await outer.get();
                    return await inner.get();
                }
                """);
        scenario("anExpressionBodyThatIsAnAsyncLambda", "[v:z] => returned z", """
                public async CompletableFuture<String> anExpressionBodyThatIsAnAsyncLambda() {
                    Supplier<CompletableFuture<Supplier<CompletableFuture<String>>>> s = async () -> async () -> await v("z");
                    Supplier<CompletableFuture<String>> inner = await s.get();
                    return await inner.get();
                }
                """);
        scenario("aBodyThatNeverCompletesNormally", "[v:1] => returned 1", """
                public async CompletableFuture<String> aBodyThatNeverCompletesNormally() {
                    Supplier<CompletableFuture<Integer>> h = async () -> {
                        while (true) {
                            return await v(1);
                        }
                    };
                    Supplier<CompletableFuture<Integer>> g = async () -> {
                        while (true) {
                            await v(2);
                        }
                    };
                    return "" + await h.get();
                }
                """);
    }

    private static Class<?> asyncClass;

    private static String sourceText() {
        StringBuilder source = new StringBuilder(HEADER);
        SCENARIOS.values().forEach(s -> {
            s.source().lines().forEach(l -> source.append("    ").append(l).append('\n'));
            source.append('\n');
        });
        return source.append("}\n").toString();
    }

    private static synchronized Class<?> compile() throws Exception {
        if (asyncClass == null) {
            asyncClass = Transpile.load("t.Case", sourceText());
        }
        return asyncClass;
    }

    @TestFactory
    Stream<DynamicTest> scenarios() {
        return SCENARIOS.keySet().stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            Class<?> type = compile();
            String expected = SCENARIOS.get(name).expected();
            assertEquals(expected, EquivalenceTest.outcome(type, name, false), "already complete futures");
            String later = EquivalenceTest.outcome(type, name, true);
            assertEquals(expected.replaceAll("^\\[.*?\\]", "[]"), later.replaceAll("^\\[.*?\\]", "[]"),
                    "futures completed later");
        }));
    }

    @Test
    void theBodyRunsSynchronouslyUntilTheFirstIncompleteAwait() throws Exception {
        String source = """
                package t;

                import java.util.ArrayList;
                import java.util.List;
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Supplier;

                public class Order {
                    public final List<String> log = new ArrayList<>();

                    public CompletableFuture<String> run(CompletableFuture<String> gate) {
                        Supplier<CompletableFuture<String>> s = async () -> {
                            log.add("in");
                            String x = await gate;
                            log.add("after " + x);
                            return x;
                        };
                        CompletableFuture<String> f = s.get();
                        log.add("returned");
                        return f;
                    }
                }
                """;
        Class<?> type = Transpile.load("t.Order", source);
        Object target = type.getConstructor().newInstance();
        CompletableFuture<String> gate = new CompletableFuture<>();
        @SuppressWarnings("unchecked")
        CompletableFuture<String> f = (CompletableFuture<String>) type.getMethod("run", CompletableFuture.class)
                .invoke(target, gate);
        @SuppressWarnings("unchecked")
        List<String> log = (List<String>) type.getField("log").get(target);
        assertEquals(List.of("in", "returned"), log);
        gate.complete("g");
        assertEquals("g", f.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("in", "returned", "after g"), log);
    }

    @Test
    void generatedLambdaHasTheShapeOfAnAsyncMethod() {
        String java = Transpile.toJava(Map.of("Shape.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Supplier;

                public class Shape {
                    Supplier<CompletableFuture<Integer>> s = async () -> await CompletableFuture.completedFuture(1);
                }
                """)).get("Shape.java");
        assertTrue(java.contains("final class $Frame {"), java);
        assertTrue(java.contains("state machine for an async lambda"), java);
    }
}

package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * {@code CompletionStage<T>} as the declared type of async methods and as the result of the target of async
 * lambdas. Each scenario runs with futures that are already complete and with futures completed later.
 */
class CompletionStageTest {

    private static final String HEADER = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.CompletionStage;
            import java.util.concurrent.TimeUnit;
            import java.util.function.Function;
            import java.util.function.Supplier;

            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;

                interface StageOp {
                    CompletionStage<String> run(String input);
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

                async CompletionStage<String> stage(String s) {
                    return s + await v("!");
                }

                async java.util.concurrent.CompletionStage<Void> voidStage(String s) {
                    log.add("void " + s);
                    await v(s);
                }

                async CompletionStage<Integer> failing() {
                    await fail("boom");
                    return 1;
                }

                static <T> CompletionStage<T> pass(Supplier<CompletionStage<T>> s) {
                    return s.get();
                }

            """;

    private record Scenario(String source, String expected) {
    }

    private static final Map<String, Scenario> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String expected, String source) {
        SCENARIOS.put(name, new Scenario(source, expected));
    }

    static {
        scenario("methodsAreAwaitedAndComposed", "[v:!, void x, v:x, v:!] => returned a!x!", """
                public async CompletableFuture<String> methodsAreAwaitedAndComposed() {
                    String a = await stage("a");
                    await voidStage("x");
                    CompletionStage<String> s = stage("x");
                    return a + await s;
                }
                """);
        scenario("aFailureCompletesTheStage", "[fail:boom] => returned boom", """
                public async CompletableFuture<String> aFailureCompletesTheStage() {
                    try {
                        await failing();
                        return "none";
                    } catch (IllegalStateException e) {
                        return e.getMessage();
                    }
                }
                """);
        scenario("theStageIsTheGeneratedFuture", "[v:!] => returned true/b!", """
                public async CompletableFuture<String> theStageIsTheGeneratedFuture() {
                    CompletionStage<String> s = stage("b");
                    boolean isFuture = s instanceof CompletableFuture<?>;
                    return isFuture + "/" + s.toCompletableFuture().join();
                }
                """);
        scenario("lambdasWithAStageResult", "[v:1, v:y, v:2] => returned 11/xy/2", """
                public async CompletableFuture<String> lambdasWithAStageResult() {
                    Function<Integer, CompletionStage<Integer>> f = async n -> n + await v(1);
                    StageOp op = async s -> "x" + await v(s);
                    Supplier<CompletionStage<Void>> g = async () -> {
                        await v(2);
                    };
                    int a = await f.apply(10);
                    String b = await op.run("y");
                    await g.get();
                    return a + "/" + b + "/" + 2;
                }
                """);
        scenario("composeWithAnAsyncLambda", "[v:b] => returned ab", """
                public async CompletableFuture<String> composeWithAnAsyncLambda() {
                    CompletableFuture<String> f = CompletableFuture.completedFuture("a")
                            .thenCompose(async s -> s + await v("b"));
                    return await f;
                }
                """);
        scenario("genericTargetInference", "[v:q] => returned q", """
                public async CompletableFuture<String> genericTargetInference() {
                    return await pass(async () -> await v("q"));
                }
                """);
        scenario("lambdaFailureAndNesting", "[fail:z, v:in] => returned z/in", """
                public async CompletableFuture<String> lambdaFailureAndNesting() {
                    Supplier<CompletionStage<String>> bad = async () -> await fail("z");
                    Supplier<CompletionStage<Supplier<CompletionStage<String>>>> outer =
                            async () -> async () -> await v("in");
                    String r;
                    try {
                        await bad.get();
                        r = "none";
                    } catch (IllegalStateException e) {
                        r = e.getMessage();
                    }
                    return r + "/" + await (await outer.get()).get();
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
    void aJavaCallerCompilesAgainstAStageMethod() throws Exception {
        Map<String, String> java = new LinkedHashMap<>(Transpile.toJava(Map.of("Svc.jasync", """
                package t;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.CompletionStage;

                public class Svc {
                    public async CompletionStage<String> greet(String name) {
                        String s = await CompletableFuture.supplyAsync(() -> "hello " + name);
                        return s;
                    }

                    public async java.util.concurrent.CompletionStage<Void> nothing() {
                        await CompletableFuture.completedFuture(1);
                    }
                }
                """)));
        assertTrue(java.get("t/Svc.java").contains("public CompletionStage<String> greet(String name)"),
                java.get("t/Svc.java"));
        java.put("t/Caller.java", """
                package t;

                import java.util.concurrent.CompletionStage;

                public class Caller {
                    public static String call() throws Exception {
                        CompletionStage<String> s = new Svc().greet("bob");
                        CompletionStage<Void> n = new Svc().nothing();
                        n.toCompletableFuture().get();
                        return s.thenApply(String::toUpperCase).toCompletableFuture().get();
                    }
                }
                """);
        ClassLoader loader = JavacHarness.compile(java);
        Object result = loader.loadClass("t.Caller").getMethod("call").invoke(null);
        assertEquals("HELLO BOB", result);
    }

    @Test
    void theGeneratedMethodKeepsTheDeclaredReturnType() {
        String java = Transpile.toJava(Map.of("Shape.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.CompletionStage;

                public class Shape {
                    async CompletionStage<Integer> m() {
                        return await CompletableFuture.completedFuture(1);
                    }
                }
                """)).get("Shape.java");
        assertTrue(java.contains("CompletionStage<Integer> m()"), java);
        assertTrue(java.contains("CompletableFuture<Integer> $result"), java);
    }
}

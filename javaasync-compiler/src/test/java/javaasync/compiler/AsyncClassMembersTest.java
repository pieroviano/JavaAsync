package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Async methods that are members of anonymous and local classes declared in ordinary methods (and, for contrast, in
 * async ones). Each scenario is a method of one class; it runs with futures that are already complete and with futures
 * completed later, and must log and return what is expected.
 */
class AsyncClassMembersTest {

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

            @SuppressWarnings({"fallthrough", "try"})
            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;
                String name = "case";

                interface AsyncOp {
                    CompletableFuture<String> run(String input);
                }

                interface Stage {
                    CompletionStage<String> go(String input);
                }

                static abstract class Base {
                    final String base;

                    Base(String base) {
                        this.base = base;
                    }

                    abstract CompletableFuture<String> go(String input);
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

                final AsyncOp fieldOp = new AsyncOp() {
                    @Override
                    public async CompletableFuture<String> run(String input) {
                        return name + ":" + await v(input);
                    }
                };

                static final AsyncOp STATIC_OP = new AsyncOp() {
                    @Override
                    public async CompletableFuture<String> run(String input) {
                        return await CompletableFuture.completedFuture("s" + input);
                    }
                };

            """;

    private record Scenario(String source, String expected) {
    }

    private static final Map<String, Scenario> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String expected, String source) {
        SCENARIOS.put(name, new Scenario(source, expected));
    }

    static {
        scenario("anonymousClassInAnOrdinaryMethod", "[v:pre1, v:pre2] => returned pre1/pre2", """
                public CompletableFuture<String> anonymousClassInAnOrdinaryMethod() {
                    String prefix = "pre";
                    int k = 1;
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            String r = await v(prefix + input);
                            return r;
                        }
                    };
                    return op.run("1").thenCompose(a -> op.run("2").thenApply(b -> a + "/" + b));
                }
                """);
        scenario("diamondAnonymousFunction", "[v:a!] => returned a!?", """
                public CompletableFuture<String> diamondAnonymousFunction() {
                    String suffix = "?";
                    Function<String, CompletableFuture<String>> f = new Function<>() {
                        @Override
                        public async CompletableFuture<String> apply(String s) {
                            return await v(s + "!") + suffix;
                        }
                    };
                    return f.apply("a");
                }
                """);
        scenario("thisIsTheAnonymousInstanceAndOuterThisIsReachable", "[v:x] => returned true/case/X/x",
                """
                public CompletableFuture<String> thisIsTheAnonymousInstanceAndOuterThisIsReachable() {
                    AsyncOp op = new AsyncOp() {
                        String own = "X";

                        @Override
                        public async CompletableFuture<String> run(String input) {
                            String v = await Case.this.v(input);
                            return this.getClass().isAnonymousClass() + "/" + Case.this.name + "/" + own + "/" + v;
                        }
                    };
                    return op.run("x");
                }
                """);
        scenario("localClassInAnOrdinaryMethod", "[v:L-a1, v:L-b2] => returned L-a,L-b", """
                public CompletableFuture<String> localClassInAnOrdinaryMethod() {
                    String tag = "L";
                    class Local implements AsyncOp {
                        private final String id;

                        Local(String id) {
                            this.id = id;
                        }

                        @Override
                        public async CompletableFuture<String> run(String input) {
                            return await v(tag + "-" + input + id).thenApply(s -> s.substring(0, 3));
                        }
                    }
                    Local one = new Local("1");
                    Local two = new Local("2");
                    return one.run("a").thenCompose(a -> two.run("b").thenApply(b -> a + "," + b));
                }
                """);
        scenario("abstractClassWithConstructorArguments", "[v:B:in:own] => returned B:in:own", """
                public CompletableFuture<String> abstractClassWithConstructorArguments() {
                    String own = "own";
                    Base b = new Base("B") {
                        @Override
                        CompletableFuture<String> go(String input) {
                            return helper(input);
                        }

                        private async CompletableFuture<String> helper(String input) {
                            return await v(base + ":" + input + ":" + own);
                        }
                    };
                    return b.go("in");
                }
                """);
        scenario("recursiveAsyncMethodOfAnAnonymousClass", "[v:3, v:2, v:1, v:0] => returned 6", """
                public CompletableFuture<String> recursiveAsyncMethodOfAnAnonymousClass() {
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            int n = await v(Integer.parseInt(input));
                            if (n == 0) {
                                return "0";
                            }
                            String rest = await run("" + (n - 1));
                            return "" + (n + Integer.parseInt(rest));
                        }
                    };
                    return op.run("3");
                }
                """);
        scenario("loopTryAndFinallyInAnAnonymousAsyncMethod", "[v:0, v:1, fail:x, v:2] => returned 0;1!;2;", """
                public CompletableFuture<String> loopTryAndFinallyInAnAnonymousAsyncMethod() {
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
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
                        }
                    };
                    return op.run("");
                }
                """);
        scenario("anExceptionFailsTheReturnedFuture", "[v:q, fail:boom] => failed java.lang.IllegalStateException: boom",
                """
                public CompletableFuture<String> anExceptionFailsTheReturnedFuture() {
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            await v(input);
                            await fail("boom");
                            return "unreachable";
                        }
                    };
                    return op.run("q");
                }
                """);
        scenario("aLocalVariableOfTheMethodShadowsACapturedOne", "[v:in, out] => returned out/in/out", """
                public CompletableFuture<String> aLocalVariableOfTheMethodShadowsACapturedOne() {
                    String x = "out";
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            String y = x;
                            String x = await v(input);
                            return y + "/" + x + "/" + Case.this.t("out");
                        }
                    };
                    return op.run("in");
                }
                """);
        scenario("anonymousClassInASynchronousLambda", "[v:1, v:2] => returned 1,2", """
                public CompletableFuture<String> anonymousClassInASynchronousLambda() {
                    Function<String, AsyncOp> make = tag -> new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            return await v(tag);
                        }
                    };
                    return make.apply("1").run("").thenCompose(a -> make.apply("2").run("").thenApply(b -> a + "," + b));
                }
                """);
        scenario("anonymousClassInAnAsyncLambda", "[v:1, v:p1, v:2] => returned p1:2", """
                public CompletableFuture<String> anonymousClassInAnAsyncLambda() {
                    Supplier<CompletableFuture<String>> s = async () -> {
                        String k = await v("1");
                        AsyncOp op = new AsyncOp() {
                            @Override
                            public async CompletableFuture<String> run(String input) {
                                return await v("p" + k) + ":" + await v(input);
                            }
                        };
                        return await op.run("2");
                    };
                    return s.get();
                }
                """);
        scenario("anonymousClassInAnAsyncMethodOfTheOuterClass", "[v:o, v:oi, v:o2] => returned oi:o2", """
                public async CompletableFuture<String> anonymousClassInAnAsyncMethodOfTheOuterClass() {
                    String o = await v("o");
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            return await v(o + input) + ":" + await v(o + 2);
                        }
                    };
                    return await op.run("i");
                }
                """);
        scenario("anonymousClassInsideTheAsyncMethodOfAnAnonymousClass", "[v:a, v:ab, v:abc] => returned abc", """
                public CompletableFuture<String> anonymousClassInsideTheAsyncMethodOfAnAnonymousClass() {
                    String a = "a";
                    AsyncOp outer = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            String b = await v(a);
                            AsyncOp inner = new AsyncOp() {
                                @Override
                                public async CompletableFuture<String> run(String i2) {
                                    String ab = await v(b + i2);
                                    return await v(ab + input);
                                }
                            };
                            return await inner.run("b");
                        }
                    };
                    return outer.run("c");
                }
                """);
        scenario("fieldInitializerAndStaticFieldInitializer", "[v:in] => returned case:in/sx", """
                public async CompletableFuture<String> fieldInitializerAndStaticFieldInitializer() {
                    return await fieldOp.run("in") + "/" + await STATIC_OP.run("x");
                }
                """);
        scenario("staticMethodWithAnAnonymousClass", "[v:s] => returned s", """
                public CompletableFuture<String> staticMethodWithAnAnonymousClass() {
                    return make(this).run("s");
                }


                static AsyncOp make(Case c) {
                    return new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            return await c.v(input);
                        }
                    };
                }
                """);
        scenario("completionStageReturnType", "[v:cs] => returned cs!", """
                public CompletableFuture<String> completionStageReturnType() {
                    Stage s = new Stage() {
                        @Override
                        public async CompletionStage<String> go(String input) {
                            return await v(input) + "!";
                        }
                    };
                    return s.go("cs").toCompletableFuture();
                }
                """);
        scenario("genericAsyncMethodOfALocalClass", "[v:1, v:g] => returned 1g", """
                public CompletableFuture<String> genericAsyncMethodOfALocalClass() {
                    class Util {
                        async <T> CompletableFuture<T> id(T value) {
                            return await v(value);
                        }
                    }
                    Util u = new Util();
                    return u.id(1).thenCompose(i -> u.id("g").thenApply(g -> i + g));
                }
                """);
        scenario("localRecordAndInterfaceWithAsyncMethods", "[v:r, v:i] => returned r/i", """
                public CompletableFuture<String> localRecordAndInterfaceWithAsyncMethods() {
                    record R(String s) {
                        async CompletableFuture<String> get(Case c) {
                            return await c.v(s);
                        }
                    }
                    interface I {
                        default async CompletableFuture<String> get(Case c) {
                            return await c.v("i");
                        }
                    }
                    class Impl implements I {
                    }
                    return new R("r").get(this).thenCompose(r -> new Impl().get(this).thenApply(i -> r + "/" + i));
                }
                """);
        scenario("synchronousMethodsOfTheSameAnonymousClassAreUntouched", "[v:s] => returned S/sync", """
                public CompletableFuture<String> synchronousMethodsOfTheSameAnonymousClassAreUntouched() {
                    Base b = new Base("sync") {
                        String upper(String s) {
                            return s.toUpperCase();
                        }

                        @Override
                        CompletableFuture<String> go(String input) {
                            return later(input).thenApply(s -> upper(s) + "/" + base);
                        }

                        async CompletableFuture<String> later(String input) {
                            return await v(input);
                        }
                    };
                    return b.go("s");
                }
                """);
        scenario("theCapturedVariableIsReadAfterEachAwait", "[v:1, v:2] => returned k=7:1,k=7:2", """
                public CompletableFuture<String> theCapturedVariableIsReadAfterEachAwait() {
                    int k = 7;
                    AsyncOp op = new AsyncOp() {
                        @Override
                        public async CompletableFuture<String> run(String input) {
                            String a = "k=" + k + ":" + await v(1);
                            String b = "k=" + k + ":" + await v(2);
                            return a + "," + b;
                        }
                    };
                    return op.run("");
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
    void noDiagnosticIsReportedForAsyncMembersOfAnonymousAndLocalClasses() {
        assertEquals(List.of(), new JavaAsyncCompiler().compile(new SourceFile("Case.jasync", sourceText()))
                .diagnostics());
    }

    @Test
    void theGeneratedJavaHasNoAsyncKeywordAndAStateMachinePerMethod() {
        String java = Transpile.toJava(Map.of("Case.jasync", sourceText())).get("t/Case.java");
        assertTrue(!java.contains("async CompletableFuture"), "no async keyword is left");
        assertTrue(java.contains("final class $Frame"), "state machines are generated");
    }
}

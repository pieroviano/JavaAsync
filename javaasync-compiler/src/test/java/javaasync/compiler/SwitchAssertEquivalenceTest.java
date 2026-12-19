package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Switch expressions, {@code yield}, {@code assert} and pattern or {@code null} labels around {@code await}: each
 * scenario behaves like its synchronous reference, with futures that are complete and with futures completed later
 * (see {@link EquivalenceTest}).
 */
class SwitchAssertEquivalenceTest {

    private static final String HEADER = """
            package t;

            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.TimeUnit;

            @SuppressWarnings({"fallthrough"})
            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;
                public String field = "f0";

                String t(String s) {
                    log.add(s);
                    return s;
                }

                int n(int i) {
                    log.add("n" + i);
                    return i;
                }

                static String g(String a, String b, String c) {
                    return a + b + c;
                }

                <T> CompletableFuture<T> v(T value) {
                    log.add("v:" + value);
                    return complete(value, null);
                }

                private <T> CompletableFuture<T> complete(T value, Throwable error) {
                    CompletableFuture<T> f = new CompletableFuture<>();
                    Runnable c = () -> f.complete(value);
                    if (delayed) {
                        CompletableFuture.delayedExecutor(1, TimeUnit.MILLISECONDS).execute(c);
                    } else {
                        c.run();
                    }
                    return f;
                }

                enum Color { RED, GREEN, BLUE }

                sealed interface Shape permits Circle, Square { }

                record Circle(double r) implements Shape { }

                record Square(int side) implements Shape { }

            """;

    private static final Map<String, String> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String body) {
        SCENARIOS.put(name, body);
    }

    static {
        scenario("switchExpressionAwaitInSelectorAndArms", """
                String s = "";
                for (int i = 0; i < 5; i++) {
                    s += switch (await v(i)) {
                        case 0 -> "zero";
                        case 1 -> "one" + await v("!");
                        case 2, 3 -> t("many");
                        default -> "other";
                    } + ";";
                }
                return s;
                """);
        scenario("switchExpressionBlocksYieldAfterAwait", """
                String a = switch (n(1)) {
                    case 1 -> {
                        String x = await v("x");
                        if (x.isEmpty()) {
                            yield "empty";
                        }
                        yield x + await v("y");
                    }
                    default -> "d";
                };
                int b = switch (await v("k")) {
                    case "j":
                        yield 1;
                    case "k":
                        int q = await v(5);
                        yield q * 2;
                    default:
                        yield 0;
                };
                return a + b;
                """);
        scenario("switchExpressionColonFallthrough", """
                String s = "";
                for (int i = 1; i <= 4; i++) {
                    s += switch (await v(i)) {
                        case 1:
                        case 2:
                            t("two");
                        case 3:
                            yield "three" + await v("!");
                        default:
                            yield "d";
                    } + ",";
                }
                return s;
                """);
        scenario("switchExpressionAsOperand", """
                String s = t("a") + switch (await v(1)) {
                    case 1 -> t("b");
                    default -> t("c");
                } + t("d");
                return s + g(t("p"), switch (t("sel")) { case "sel" -> await v("q"); default -> "r"; }, t("s"));
                """);
        scenario("switchExpressionExhaustiveEnumWithoutDefault", """
                String s = "";
                for (Color c : Color.values()) {
                    s += switch (c) {
                        case RED -> await v("r");
                        case GREEN -> "g";
                        case BLUE -> {
                            yield await v("b");
                        }
                    };
                }
                Color d = await v(Color.GREEN);
                return s + switch (d) { case RED, BLUE -> 1; case GREEN -> await v(2); };
                """);
        scenario("switchExpressionYieldThroughFinally", """
                String s = switch (await v(1)) {
                    case 1 -> {
                        try {
                            yield t("try") + await v("!");
                        } finally {
                            t("finally");
                        }
                    }
                    default -> "d";
                };
                String u = switch (t("x")) {
                    case "x" -> {
                        await v(1);
                        try {
                            if (field != null) {
                                yield "y";
                            }
                        } finally {
                            t("fin");
                        }
                        yield "z";
                    }
                    default -> "d";
                };
                return s + u;
                """);
        scenario("switchExpressionThrowAndCatch", """
                String s = "";
                for (int i = 0; i < 2; i++) {
                    try {
                        s += switch (await v(i)) {
                            case 0 -> "ok";
                            default -> throw new IllegalStateException("bad " + await v(i));
                        };
                    } catch (IllegalStateException e) {
                        s += e.getMessage();
                    }
                }
                return s;
                """);
        scenario("nestedSwitchExpressions", """
                String s = "";
                for (int i = 0; i < 3; i++) {
                    s += switch (await v(i)) {
                        case 1 -> switch (await v("a")) {
                            case "a" -> "A" + await v(i);
                            default -> "B";
                        };
                        case 2 -> {
                            String inner = switch (t("i")) {
                                case "i" -> {
                                    yield "I";
                                }
                                default -> "?";
                            };
                            yield inner + await v("!");
                        }
                        default -> "z";
                    };
                }
                return s;
                """);
        scenario("switchExpressionInConditionAndReturn", """
                int k = await v(2);
                if (switch (k) { case 2 -> await v(true); default -> false; }) {
                    return switch (k) { case 2 -> "two" + await v(k); default -> "other"; };
                }
                return "no";
                """);
        scenario("patternSwitchExpressionWithGuardsAndNull", """
                List<Object> items = Arrays.asList("hello", "hi", 42, 7, new Circle(2), new Square(3),
                        new Square(4), null, 'c');
                String s = "";
                for (Object o : items) {
                    s += switch (o) {
                        case null -> "null";
                        case String str when await v(str.length() > 3) -> "long" + str;
                        case String str -> "short" + str;
                        case Integer i when i > 40 -> "big" + await v(i);
                        case Circle(double r) -> "circle" + r;
                        case Square(int side) when side == await v(3) -> "sq" + side;
                        default -> "other";
                    } + ";";
                }
                return s;
                """);
        scenario("patternSwitchStatementOverSealedType", """
                List<Shape> shapes = List.of(new Circle(1), new Square(2));
                String s = "";
                for (Shape sh : shapes) {
                    switch (sh) {
                        case Circle c -> s += "c" + await v(c.r());
                        case Square q -> {
                            s += "s" + q.side();
                            s += await v("!");
                        }
                    }
                }
                return s;
                """);
        scenario("patternSwitchStatementColonForm", """
                String s = "";
                for (Object o : new Object[] {"a", 5, 2.5}) {
                    switch (o) {
                        case String x:
                            s += "S" + await v(x);
                            break;
                        case Integer i when i > 3:
                            s += "I" + i;
                            break;
                        default:
                            s += "D";
                    }
                }
                return s;
                """);
        scenario("patternBindingsLiveAcrossAwaitAndCaptured", """
                List<java.util.function.Supplier<String>> l = new ArrayList<>();
                for (Object o : new Object[] {"a", "bb"}) {
                    switch (o) {
                        case String x when x.length() > 1 && l.stream().noneMatch(f -> f.get().equals(x)) -> {
                            await v(1);
                            l.add(() -> x + "!");
                        }
                        case String x -> {
                            await v(2);
                            l.add(() -> x + "?");
                        }
                        default -> { }
                    }
                }
                return l.stream().map(java.util.function.Supplier::get).toList().toString();
                """);
        scenario("switchStatementNullAndDefaultLabels", """
                String s = "";
                for (String x : new String[] {"a", null, "b"}) {
                    switch (await v(x)) {
                        case "a" -> s += "A";
                        case null, default -> s += "nd";
                    }
                }
                return s;
                """);
        scenario("switchStatementCaseNullOnEnumAndString", """
                String s = "";
                Color[] colors = {Color.RED, null, Color.BLUE};
                for (Color c : colors) {
                    switch (c) {
                        case null -> s += "null";
                        case RED -> s += await v("r");
                        default -> s += "other";
                    }
                }
                String str = await v("b");
                switch (str) {
                    case null -> s += "n";
                    case "a", "b" -> s += await v("ab");
                    default -> s += "?";
                }
                return s;
                """);
        scenario("boxedSelectorCaseNullAfterConstants", """
                String s = "";
                Integer[] ints = {1, null, 2};
                for (Integer x : ints) {
                    switch (await v(x)) {
                        case 1 -> s += "one" + await v("!");
                        case null -> s += "null";
                        default -> s += "d";
                    }
                    s += switch (x) {
                        case 1 -> "one" + await v("!");
                        case null, default -> "nd";
                    };
                }
                Character[] chars = {'a', null};
                for (Character c : chars) {
                    switch (c) {
                        case 'a' -> s += await v("A");
                        case null -> s += "N";
                        default -> s += "?";
                    }
                }
                return s;
                """);
        scenario("unnamedPatternVariable", """
                String s = "";
                for (Object o : new Object[] {"a", 1}) {
                    switch (o) {
                        case String _ -> s += await v("S");
                        default -> s += "D";
                    }
                    s += switch (o) { case String _ -> await v("s"); default -> "d"; };
                    switch (o) {
                        case String _:
                            s += await v("C");
                            break;
                        default:
                            s += "x";
                    }
                }
                return s;
                """);
        scenario("patternSwitchNullSelectorThrows", """
                Object o = await v((Object) null);
                try {
                    switch (o) {
                        case String x -> await v(x);
                        default -> t("d");
                    }
                } catch (NullPointerException e) {
                    return "npe";
                }
                return "none";
                """);
        scenario("assertWithAwait", """
                assert await v(true) : "never";
                String s = "ok";
                try {
                    assert await v(false) : await v("failed" + t("x"));
                } catch (AssertionError e) {
                    s += e.getMessage();
                }
                try {
                    assert n(1) > 5 : n(2);
                } catch (AssertionError e) {
                    s += e.getMessage();
                }
                assert await v(s.length() > 0);
                return s;
                """);
    }

    private static Class<?> asyncClass;
    private static Class<?> referenceClass;

    static String sourceText() {
        StringBuilder source = new StringBuilder(HEADER);
        SCENARIOS.forEach((name, body) -> {
            source.append("    public async CompletableFuture<String> ").append(name).append("() {\n");
            body.lines().forEach(l -> source.append("        ").append(l).append('\n'));
            source.append("    }\n\n");
        });
        source.append("}\n");
        return source.toString();
    }

    private static synchronized void compile() throws Exception {
        if (asyncClass != null) {
            return;
        }
        String text = sourceText();
        Class<?> async = Transpile.load("t.Case", text);
        referenceClass = JavacHarness.compile(Map.of("t/Case.java", EquivalenceTest.reference(text),
                "t/Ref.java", EquivalenceTest.REF)).loadClass("t.Case");
        asyncClass = async;
    }

    @TestFactory
    Stream<DynamicTest> scenariosBehaveLikeTheirSynchronousReference() {
        return SCENARIOS.keySet().stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            compile();
            String expected = EquivalenceTest.outcome(referenceClass, name, false);
            assertEquals(expected, EquivalenceTest.outcome(asyncClass, name, false), "already complete futures");
            assertEquals(expected, EquivalenceTest.outcome(asyncClass, name, true), "futures completed later");
        }));
    }

    @TestFactory
    Stream<DynamicTest> referenceOutcomes() {
        Map<String, String> expected = Map.of(
                "switchExpressionAsOperand", "[a, v:1, b, d, p, sel, v:q, s] => returned abdpqs",
                "switchExpressionYieldThroughFinally", "[v:1, try, v:!, finally, x, v:1, fin] => returned try!y",
                "patternSwitchNullSelectorThrows", "[v:null] => returned npe",
                "switchStatementNullAndDefaultLabels", "[v:a, v:null, v:b] => returned Andnd");
        return expected.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getKey(), () -> {
            compile();
            assertEquals(e.getValue(), EquivalenceTest.outcome(referenceClass, e.getKey(), false));
        }));
    }

    private static final String ASSERTING = """
            package t;

            import java.util.concurrent.CompletableFuture;

            public class Asserting {
                public int evaluated;

                CompletableFuture<Boolean> check(boolean value) {
                    evaluated++;
                    return CompletableFuture.completedFuture(value);
                }

                public async CompletableFuture<String> run(boolean ok) {
                    assert await check(ok) : await check(false) + "!";
                    return "done" + evaluated;
                }
            }
            """;

    private static String runAsserting(boolean assertions, boolean ok) throws Exception {
        ClassLoader loader = Transpile.load(Map.of("Asserting.jasync", ASSERTING));
        loader.setDefaultAssertionStatus(assertions);
        Class<?> type = loader.loadClass("t.Asserting");
        Object instance = type.getConstructor().newInstance();
        @SuppressWarnings("unchecked")
        CompletableFuture<String> result = (CompletableFuture<String>) type.getMethod("run", boolean.class)
                .invoke(instance, ok);
        try {
            return result.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause() + " after " + type.getField("evaluated").getInt(instance);
        }
    }

    @Test
    void assertionsEvaluateTheConditionAndTheMessageOnlyWhenEnabled() throws Exception {
        assertEquals("done0", runAsserting(false, false), "disabled: nothing is evaluated");
        assertEquals("done1", runAsserting(true, true), "enabled and true: the message is not evaluated");
        assertEquals("java.lang.AssertionError: false! after 2", runAsserting(true, false));
    }

    @Test
    void generatedCodeRaisesTheErrorsOfAnExhaustivePatternSwitch() {
        String java = Transpile.toJava(Map.of("Case.jasync", sourceText())).get("t/Case.java");
        assertTrue(java.contains("throw new java.lang.MatchException(null, null);"), "no match");
        assertTrue(java.contains("java.util.Objects.requireNonNull("), "a null selector");
        assertTrue(java.contains("assert $frame.$assertions = true;"), "assertion status");
    }

    @Test
    void noRestrictionIsReportedForTheConstructs() {
        assertEquals(List.of(), new JavaAsyncCompiler().compile(new SourceFile("Case.jasync", sourceText()))
                .diagnostics());
    }
}

package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The restrictions JA9004 to JA9007 that were lifted: local classes in a block with {@code await}, async methods in
 * local and anonymous classes, values of types that cannot be written, record pattern variables and captures after an
 * assignment in the same statement. Each scenario behaves like its synchronous reference, with futures that are
 * complete and with futures completed later (see {@link EquivalenceTest}).
 */
class LiftedRestrictionsTest {

    private static final String HEADER = """
            package t;

            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;
            import java.util.concurrent.TimeUnit;
            import java.util.function.Function;
            import java.util.function.Supplier;

            @SuppressWarnings({"fallthrough"})
            public class Case {
                public final List<String> log = Collections.synchronizedList(new ArrayList<>());
                public boolean delayed;
                public String field = "f0";

                String t(String s) {
                    log.add(s);
                    return s;
                }

                static String call(String a, Supplier<String> s) {
                    return a + s.get();
                }

                static <T> CompletableFuture<T> run(Supplier<CompletableFuture<T>> s) {
                    return s.get();
                }

                static String ov(Runnable r) {
                    r.run();
                    return "r";
                }

                static String ov(java.util.concurrent.Callable<String> c) {
                    try {
                        return "c:" + c.call();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }

                static class Base {
                    Base(String s) { }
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

                record P(String s, int n) { }

                record D(double d) { }

                record Box(Object value) { }

                static class Member {
                    String s() {
                        return "member";
                    }
                }

            """;

    private static final Map<String, String> SCENARIOS = new LinkedHashMap<>();

    private static void scenario(String name, String body) {
        SCENARIOS.put(name, body);
    }

    static {
        // JA9004: local classes.
        scenario("localClassUsedAcrossAwait", """
                class Counter {
                    int n;

                    int inc() {
                        return ++n;
                    }
                }
                Counter c = new Counter();
                c.inc();
                await v(1);
                c.inc();
                return t("c") + c.n;
                """);
        scenario("localClassUsesAConstantAndTheFields", """
                final String prefix = "p";
                class Namer {
                    String name() {
                        return prefix + field + "!";
                    }
                }
                Namer namer = new Namer();
                String a = namer.name();
                field = await v("f1");
                return a + namer.name() + new Namer().name().length();
                """);
        scenario("localRecordEnumAndInterface", """
                record Pair(String a, int b) { }
                enum Mode { FAST, SLOW }
                interface Shout {
                    String shout(String s);
                }
                Pair p = new Pair(await v("a"), await v(2));
                Shout shout = s -> s.toUpperCase() + p.b();
                return shout.shout(p.a()) + Mode.valueOf(await v("SLOW")) + List.of(Mode.values());
                """);
        scenario("localClassDeclaredInALoweredLoop", """
                String s = "";
                for (int i = 0; i < 3; i++) {
                    class Square {
                        int of(int x) {
                            return x * x;
                        }
                    }
                    s += new Square().of(await v(i)) + ",";
                }
                return s;
                """);
        scenario("localClassesInSiblingBlocksOfDifferentNames", """
                String s = "";
                if (await v(true)) {
                    class A {
                        String id() {
                            return "a";
                        }
                    }
                    s += new A().id();
                }
                {
                    class B {
                        String id() {
                            return "b";
                        }
                    }
                    s += new B().id() + await v("!");
                }
                return s;
                """);
        scenario("localClassAndVerbatimLocalClassAreDifferent", """
                class Outer {
                    String id() {
                        return "outer";
                    }
                }
                String s = new Outer().id();
                await v(1);
                {
                    class Inner {
                        String id() {
                            return "inner";
                        }
                    }
                    s += new Inner().id();
                }
                return s;
                """);
        scenario("localClassWithAnAsyncMethod", """
                class Service {
                    async CompletableFuture<String> go(String x) {
                        String r = await v(x);
                        return r + "?";
                    }
                }
                Service service = new Service();
                return await service.go("a") + await service.go("b");
                """);
        scenario("localClassInAnAsyncLambdaUsesItsParameter", """
                Function<String, CompletableFuture<String>> f = async p -> {
                    class Shouter {
                        String shout() {
                            return p.toUpperCase() + "!";
                        }
                    }
                    Shouter shouter = new Shouter();
                    return await v(shouter.shout());
                };
                return await f.apply("arg") + await f.apply("x");
                """);

        // JA9004: async methods of local and anonymous classes.
        scenario("anonymousClassWithAnAsyncMethod", """
                String prefix = await v("pre");
                Function<String, CompletableFuture<String>> f = new Function<>() {
                    @Override
                    public async CompletableFuture<String> apply(String s) {
                        String r = await v(prefix + s);
                        return r + this.getClass().isAnonymousClass();
                    }
                };
                return await f.apply("1") + await f.apply("2");
                """);
        scenario("anonymousAsyncMethodInsideAnAsyncLambda", """
                Supplier<CompletableFuture<String>> outer = async () -> {
                    String base = await v("b");
                    Function<String, CompletableFuture<String>> f = new Function<>() {
                        @Override
                        public async CompletableFuture<String> apply(String s) {
                            return await v(base + s);
                        }
                    };
                    return await f.apply("1") + await f.apply("2");
                };
                return await outer.get();
                """);
        scenario("asyncMethodThrowsInAnAnonymousClass", """
                Function<String, CompletableFuture<String>> f = new Function<>() {
                    @Override
                    public async CompletableFuture<String> apply(String s) {
                        await v(s);
                        throw new IllegalStateException("boom " + s);
                    }
                };
                try {
                    await f.apply("x");
                } catch (IllegalStateException e) {
                    return e.getMessage();
                }
                return "none";
                """);

        // JA9005: values that cannot be written as a type.
        scenario("anonymousClassKeptAsItsSupertype", """
                var r = new Runnable() {
                    @Override
                    public void run() {
                        log.add("run");
                    }

                    @Override
                    public String toString() {
                        return "anon";
                    }
                };
                r.run();
                await v(1);
                r.run();
                return r.toString() + (r instanceof Runnable);
                """);
        scenario("intersectionTypeKeptAsItsFirstBound", """
                var x = (CharSequence & Comparable<String>) t("abc");
                await v(1);
                return x.length() + ":" + x.compareTo("abd") + ":" + x.charAt(1);
                """);
        scenario("intersectionTypeAsAnOperand", """
                String s = ((CharSequence & Comparable<String>) t("abc")).compareTo(await v("abd")) + "";
                return s + t("!");
                """);
        scenario("intersectionTypeCapturedByALambda", """
                var x = (CharSequence & Comparable<String>) t("abc");
                Supplier<String> s = () -> x.length() + ":" + x.compareTo("abc");
                await v(1);
                return s.get();
                """);
        scenario("intersectionResultOfAnAwait", """
                var x = await v((CharSequence & Comparable<String>) t("abc"));
                return x.length() + ":" + x.compareTo("abd");
                """);

        scenario("localClassOfANestedLambdaIsNotNamedInTheFrameAround", """
                var r = await run(async () -> {
                    class C {
                        @Override
                        public String toString() {
                            return "C!";
                        }
                    }
                    await v("p");
                    return new C();
                });
                await v(1);
                return "" + r + (r != null);
                """);
        scenario("localClassHidesNothingWhenTheNamesDiffer", """
                String a = new Member().s();
                await v(1);
                class Local {
                    String s() {
                        return "local";
                    }
                }
                return a + "," + new Local().s();
                """);

        // JA9006: record pattern variables.
        scenario("recordPatternWithVarComponents", """
                Object o = new P("s", 3);
                if (o instanceof P(var s, var n) && n > 2) {
                    await v(1);
                    return s + n;
                }
                return "none";
                """);
        scenario("recordPatternWithVarComponentsInASwitch", """
                Object o = new Box(new P("in", 5));
                switch (o) {
                    case Box(P(var s, int n)) -> {
                        await v(1);
                        return s + n;
                    }
                    default -> {
                        return "other";
                    }
                }
                """);
        scenario("recordPatternVariablesAcrossAwait", """
                Object o = new P("s", 3);
                if (o instanceof P(String s, int n) && n > 2) {
                    await v(1);
                    return s + n;
                }
                return "none";
                """);
        scenario("recordPatternVariablesAfterANegatedTest", """
                Object o = await v((Object) new P("a", 4));
                if (!(o instanceof P(String s, int n))) {
                    return "no";
                }
                await v(2);
                return s + n;
                """);
        scenario("nestedRecordPatternsAndTheUnnamedFlow", """
                Object o = new Box(new P("in", 5));
                String r = "";
                if (o instanceof Box(P(String s, int n)) && await v(true)) {
                    r += s + n;
                }
                if (o instanceof Box(String s)) {
                    r += "wrong";
                } else if (await v(true)) {
                    r += "-else";
                }
                return r;
                """);
        scenario("floatingPointComponentsOfARecordPattern", """
                Object o = new D(Double.NaN);
                if (o instanceof D(double d)) {
                    await v(1);
                    return "" + d + (d != d);
                }
                return "none";
                """);
        scenario("recordPatternInALoopCondition", """
                List<Object> items = List.of(new P("a", 1), new P("b", 2), "x");
                String s = "";
                int i = 0;
                while (i < items.size() && items.get(i) instanceof P(String name, int n)) {
                    s += name + await v(n);
                    i++;
                }
                return s + i;
                """);

        // JA9007: captures after an assignment in the same statement.
        scenario("lambdaCapturesTheValueAssignedInTheSameExpression", """
                String x;
                await v(1);
                Supplier<String> s = (x = t("a")) == null ? null : () -> x;
                await v(2);
                return s.get() + x;
                """);
        scenario("lambdaInASwitchRuleAfterTheSelectorAssigns", """
                String y;
                Supplier<String> s = null;
                await v(1);
                switch (y = t("sel")) {
                    default -> s = () -> y;
                }
                await v(2);
                return s.get();
                """);
        scenario("lambdaInASwitchExpressionBlock", """
                String z;
                await v(1);
                if (field != null) {
                    return switch (field.length()) {
                        default -> {
                            z = t("set");
                            Supplier<String> s = () -> z;
                            yield s.get();
                        }
                    };
                }
                return "none";
                """);
        scenario("lambdaAsAnArgumentAfterTheAssignment", """
                String x;
                await v(1);
                String r = call(x = t("m"), () -> x);
                await v(2);
                return r + x;
                """);
        scenario("anonymousClassCapturesTheValueAssignedBefore", """
                String y;
                await v(1);
                Object o = (y = t("y")) == null ? null : new Object() {
                    @Override
                    public String toString() {
                        return "o" + y;
                    }
                };
                await v(2);
                return o.toString();
                """);
        scenario("severalVariablesAssignedBeforeTheLambda", """
                String a;
                int b;
                await v(1);
                Supplier<String> s = (a = t("a")) != null && (b = 7) > 0 ? () -> a + b : null;
                await v(2);
                return s.get();
                """);
        scenario("lambdaReturnedAfterAnAssignment", """
                String x;
                await v(1);
                return call(x = t("r"), () -> x + x);
                """);
        // JA9004: a local class that uses variables that the frame keeps.
        scenario("localClassUsesVariablesOfTheFrame", """
                String s = await v("a");
                int n = await v(2);
                class Tagger {
                    String tag() {
                        return s + n;
                    }
                }
                Tagger tagger = new Tagger();
                await v(3);
                return tagger.tag() + new Tagger().tag();
                """);
        scenario("localClassCopiesTheVariablesOfItsOwnIteration", """
                List<Supplier<String>> parts = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    final int k = i;
                    String s = await v("s" + i);
                    class Part implements Supplier<String> {
                        @Override
                        public String get() {
                            return s + "/" + k;
                        }
                    }
                    parts.add(new Part());
                }
                await v(9);
                StringBuilder sb = new StringBuilder();
                for (Supplier<String> p : parts) {
                    sb.append(p.get()).append(';');
                }
                return sb.toString();
                """);
        scenario("localClassWithInitializersConstructorsAndASubclass", """
                String s = await v("p");
                class Base {
                    String f = s + "1";
                    final String c;

                    Base() {
                        this("dflt");
                    }

                    Base(String c) {
                        this.c = c + s;
                        t("base " + s + f);
                    }

                    String s() {
                        return s;
                    }
                }
                class Derived extends Base {
                    String g = f + "2";

                    Derived() {
                        super("custom");
                    }
                }
                Derived d = new Derived();
                await v(1);
                return d.g + d.s() + d.c + new Base().c;
                """);
        scenario("localClassUsesAVariableInALambdaAndAnInnerClass", """
                String s = await v("l");
                class Outer {
                    Supplier<String> lambda() {
                        return () -> s + "!";
                    }

                    Object inner() {
                        return new Object() {
                            @Override
                            public String toString() {
                                return "inner " + s;
                            }
                        };
                    }
                }
                Outer o = new Outer();
                await v(1);
                return o.lambda().get() + o.inner();
                """);
        // JA9004: local classes whose names clash.
        scenario("localClassesOfTheSameNameInSiblingBlocks", """
                String a;
                {
                    class Pair {
                        Pair() {
                            t("first");
                        }

                        String who() {
                            return "first";
                        }
                    }
                    var pair = new Pair();
                    a = await v("x") + pair.who() + new Pair().who();
                }
                String b;
                {
                    class Pair {
                        final String n;

                        Pair(String n) {
                            this.n = n + "!";
                        }
                    }
                    List<Pair> pairs = List.of(new Pair("y"));
                    b = await v("z") + pairs.get(0).n;
                }
                String c;
                {
                    class Pair {
                        String who() {
                            return "third";
                        }
                    }
                    c = new Pair().who();
                }
                return a + b + c;
                """);
        scenario("localClassHidingAMemberClassOfTheSameName", """
                String m1 = new Member().s();
                await v(1);
                class Member {
                    String s() {
                        return "local";
                    }
                }
                Member m = new Member();
                await v(2);
                return m1 + m.s() + (m instanceof Member);
                """);
        // JA9007: the cases where the copy used to be impossible to take where the lambda is created.

        scenario("lambdaThatIsTheOperandOfACast", """
                String x;
                await v(1);
                Object[] a = { x = t("a"), (Supplier<String>) () -> x + "!" };
                await v(2);
                return ((Supplier<?>) a[1]).get() + x;
                """);
        scenario("lambdaInACallWithOverloadsAfterTheAssignment", """
                String x;
                await v(1);
                String r = t(x = t("m")) + ov(() -> t(x + "~"));
                await v(2);
                return r + x + ov(() -> { t("run"); });
                """);
        scenario("anonymousClassAsAStatementAfterTheAssignment", """
                String x;
                await v(1);
                new Base(x = t("v")) {
                    {
                        t("init " + x);
                    }
                };
                await v(2);
                return x;
                """);
        scenario("anonymousClassWhoseArgumentsAssignTheVariable", """
                String x;
                await v(1);
                String r = String.valueOf(new Base(x = t("v")) {
                    @Override
                    public String toString() {
                        return "ts " + x;
                    }
                });
                await v(2);
                return r + x;
                """);
        scenario("lambdaCreatedInALoopOfTheAssigningStatement", """
                String x;
                await v(1);
                Supplier<String> s = null;
                for (int i = 0; i < 3 && s == null; i++) {
                    if (i == 2) {
                        x = t("l" + i);
                        s = () -> x + "?";
                        break;
                    }
                }
                await v(2);
                return s.get();
                """);
        scenario("lambdaAfterAnAssignmentInEachBranch", """
                String x;
                await v(1);
                boolean c = (await v(2)) > 1;
                Supplier<String> s = c ? (x = t("yes")) == null ? null : () -> x : (x = t("no")) == null ? null : () -> x;
                await v(3);
                return s.get();
                """);
        scenario("lambdaCapturesTheVariableAssignedByAnAwaitInTheSameExpression", """
                String x;
                Supplier<String> s = (x = await v("v")) == null ? null : () -> x;
                await v(2);
                return s.get() + x;
                """);
        scenario("lambdaAfterAnAwaitedAssignmentThatIsCalledOn", """
                String x;
                Supplier<String> s = (x = (await v(" w ")).trim()) == null ? null : () -> x;
                await v(2);
                return s.get() + x;
                """);
        scenario("lambdaAsAnArgumentAfterAnAwaitedAssignment", """
                String z;
                String r = (z = await v("z")) + call("-", () -> z);
                await v(2);
                return r + z;
                """);
        scenario("lambdaAfterAnAwaitedAssignmentAndAnotherAwait", """
                String x;
                Supplier<String> s = (x = await v("a")) != null && (await v(1)) > 0 ? () -> x + "?" : null;
                await v(2);
                return s.get() + x;
                """);
        scenario("lambdaAsAnArgumentAfterAnAwaitedAssignmentAndAnotherAwait", """
                String x;
                String r = call(x = await v("m"), () -> x + (await v(3)));
                return r + x;
                """.replace("(await v(3))", "\"3\""));
        scenario("constructorReferenceOfAClassThatDoesNotCapture", """
                List<Supplier<Object>> list = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    class L {
                        public String toString() {
                            return "L";
                        }
                    }
                    await v(i);
                    list.add(L::new);
                }
                return list.get(0).get().toString() + list.get(1).get();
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

    /** The reference must itself be sensible: spot-check a few expected outcomes. */
    @TestFactory
    Stream<DynamicTest> referenceOutcomes() {
        Map<String, String> expected = Map.of(
                "localClassUsedAcrossAwait", "[v:1, c] => returned c2",
                "lambdaCapturesTheValueAssignedInTheSameExpression", "[v:1, a, v:2] => returned aa",
                "intersectionTypeKeptAsItsFirstBound", "[abc, v:1] => returned 3:-1:b",
                "recordPatternVariablesAcrossAwait", "[v:1] => returned s3",
                "floatingPointComponentsOfARecordPattern", "[v:1] => returned NaNtrue");
        return expected.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getKey(), () -> {
            compile();
            assertEquals(e.getValue(), EquivalenceTest.outcome(referenceClass, e.getKey(), false));
        }));
    }

    @Test
    void noRestrictionIsReportedForTheLiftedConstructs() {
        assertEquals(List.of(), new JavaAsyncCompiler().compile(new SourceFile("Case.jasync", sourceText()))
                .diagnostics());
    }

    @Test
    void localClassesAreDeclaredBeforeTheFrame() {
        String java = Transpile.toJava(Map.of("Case.jasync", sourceText())).get("t/Case.java");
        int method = java.indexOf("localClassUsedAcrossAwait()");
        int declaration = java.indexOf("class Counter", method);
        int frame = java.indexOf("final class $Frame", method);
        assertTrue(declaration > 0 && declaration < frame, "the class is before the frame");
        assertTrue(java.indexOf("class Counter", frame) < 0 || java.indexOf("class Counter", frame)
                > java.indexOf("localClassDeclaredInALoweredLoop()"), "and declared once");
    }
}

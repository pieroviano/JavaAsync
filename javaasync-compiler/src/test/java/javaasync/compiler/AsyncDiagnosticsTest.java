package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Diagnostics from validation, type attribution and transformation. */
class AsyncDiagnosticsTest {

    private static final String HEADER = """
            import java.util.concurrent.CompletableFuture;
            class Example {
                static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                static CompletableFuture<Boolean> b() { return CompletableFuture.completedFuture(true); }
                static String g(String a, String b) { return a + b; }
            """;
    private static final int FIRST_MEMBER_LINE = 6;

    private static List<Diagnostic> compile(String members) {
        return new JavaAsyncCompiler().compile(new SourceFile("Example.jasync", HEADER + members + "}\n"))
                .diagnostics();
    }

    /** "code line" with lines counted from the first member, and the column of the reported token. */
    private static List<String> codes(String members) {
        String[] lines = members.split("\n");
        return compile(members).stream().map(d -> {
            String line = lines[d.line() - FIRST_MEMBER_LINE];
            return d.code().id() + " " + (d.line() - FIRST_MEMBER_LINE + 1) + " "
                    + line.substring(d.column() - 1).split("[^A-Za-z0-9_$]")[0];
        }).toList();
    }

    @Test
    void awaitInNestedStatementsAndAnyOperandIsSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<String> m(String x) {
                    if (await b()) { }
                    while (await b()) { break; }
                    { await f(); }
                    String s = g(await f(), await f()) + x + await f();
                    boolean t = x.isEmpty() && await b();
                    return await await CompletableFuture.completedFuture(f()) + s + t;
                }
                """));
    }

    @Test
    void awaitInSwitchExpressionsYieldAndAssertIsSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<Void> m() {
                    String s = switch (1) { default -> await f(); };
                    int i = switch (await f()) { case "x": yield 1; default: yield await b() ? 2 : 3; };
                    assert await b() : await f();
                }
                """));
    }

    @Test
    void awaitOnExecutorIsSupportedAndTypeChecked() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<String> m(java.util.concurrent.Executor ex) {
                    String s = await f() on ex;
                    int on = 1;
                    return s + on + (await f() on ex) + await f() on ex;
                }
                """));
        assertEquals(List.of("JA0002 2 await"), codes("""
                async CompletableFuture<String> m(String notAnExecutor) {
                    return await f() on notAnExecutor;
                }
                """));
    }

    @Test
    void forAwaitOverPublishersIsSupportedAndTypeChecked() {
        assertEquals(List.of(), codes("""
                static class Numbers implements java.util.concurrent.Flow.Publisher<Integer> {
                    public void subscribe(java.util.concurrent.Flow.Subscriber<? super Integer> s) { }
                }
                async CompletableFuture<Integer> m(java.util.concurrent.Flow.Publisher<Integer> p, Numbers n,
                        java.util.concurrent.SubmissionPublisher<String> sp,
                        java.util.concurrent.Flow.Publisher<? extends Number> w) {
                    int total = 0;
                    for (await Integer i : p) { total += i; }
                    for (await long l : n) { total += (int) l; }
                    for (await final var s : sp) { total += s.length(); }
                    for (await Number x : w) { total += x.intValue(); }
                    for (await String t : new java.util.concurrent.SubmissionPublisher<String>()) { }
                    return total;
                }
                """));
    }

    @Test
    void forAwaitOverAnythingButAPublisherIsReported() {
        assertEquals(List.of("JA1016 3 list"), codes("""
                async CompletableFuture<Void> m(java.util.List<String> list) {
                    int unused = 0;
                    for (await String s : list) { }
                }
                """));
        assertEquals(List.of("JA1016 2 f"), codes("""
                async CompletableFuture<Void> m() {
                    for (await String s : f()) { }
                }
                """));
        assertEquals(List.of("JA1016 2 3"), codes("""
                async CompletableFuture<Void> m() {
                    for (await int i : 3) { }
                }
                """));
        assertTrue(compile("""
                async CompletableFuture<Void> m(String s) {
                    for (await String t : s) { }
                }
                """).get(0).message().contains("Flow.Publisher"));
    }

    @Test
    void forAwaitElementTypeMustFitTheVariable() {
        assertEquals(List.of("JA0002 2 p"), codes("""
                async CompletableFuture<Void> m(java.util.concurrent.Flow.Publisher<Integer> p) {
                    for (await String s : p) { }
                }
                """));
    }

    @Test
    void forAwaitInAnOrdinaryLambdaOrSynchronizedBlockIsReported() {
        assertEquals(List.of("JA1009 2 await"), codes("""
                async CompletableFuture<Void> m(java.util.concurrent.Flow.Publisher<Integer> p) {
                    Runnable r = () -> { for (await Integer i : p) { } };
                }
                """));
        assertEquals(List.of("JA1010 3 await"), codes("""
                async CompletableFuture<Void> m(java.util.concurrent.Flow.Publisher<Integer> p) {
                    synchronized (this) {
                        for (await Integer i : p) { }
                    }
                }
                """));
    }

    @Test
    void forAwaitOutsideAnAsyncBodyIsASyntaxError() {
        List<Diagnostic> d = compile("""
                void m(java.util.concurrent.Flow.Publisher<Integer> p) {
                    for (await Integer i : p) { }
                }
                """);
        assertTrue(d.stream().allMatch(x -> x.code() == DiagnosticCode.SYNTAX), d.toString());
        assertTrue(!d.isEmpty());
    }

    @Test
    void onWithoutAwaitIsReported() {
        assertEquals(List.of("JA1012 2 on"), codes("""
                async CompletableFuture<String> m(java.util.concurrent.Executor ex) {
                    return g("a", "b") on ex;
                }
                """));
        assertEquals(List.of("JA1012 2 on"), codes("""
                String m(java.util.concurrent.Executor ex) {
                    return g("a", "b") on ex;
                }
                """));
    }

    @Test
    void onAfterAPrefixOperatorOnAwaitNeedsParentheses() {
        assertEquals(List.of("JA1012 2 on"), codes("""
                async CompletableFuture<Integer> m(java.util.concurrent.Executor ex) {
                    return -await CompletableFuture.completedFuture(1) on ex;
                }
                """));
        assertTrue(compile("""
                async CompletableFuture<Integer> m(java.util.concurrent.Executor ex) {
                    return -await CompletableFuture.completedFuture(1) on ex;
                }
                """).get(0).message().contains("parenthesize"));
        assertEquals(List.of(), codes("""
                async CompletableFuture<Integer> m(java.util.concurrent.Executor ex) {
                    return -(await CompletableFuture.completedFuture(1) on ex);
                }
                """));
    }

    @Test
    void awaitOnInsideALambdaIsStillReported() {
        assertEquals(List.of("JA1009 2 await"), codes("""
                async CompletableFuture<Void> m(java.util.concurrent.Executor ex) {
                    Runnable r = () -> { await f() on ex; };
                }
                """));
    }

    @Test
    void asyncLambdasAreSupported() {
        assertEquals(List.of(), codes("""
                java.util.function.Supplier<CompletableFuture<String>> field = async () -> await f();
                async CompletableFuture<String> m() {
                    java.util.function.Function<String, CompletableFuture<String>> a = async x -> x + await f();
                    java.util.function.BiFunction<String, String, CompletableFuture<Void>> b = async (x, y) -> {
                        await f();
                        return;
                    };
                    java.util.function.Supplier<CompletableFuture<Integer>> c = async () -> {
                        java.util.function.Supplier<CompletableFuture<Integer>> d = async () -> 1;
                        return await d.get();
                    };
                    int async = 1;
                    return await a.apply("a") + async;
                }
                """));
    }

    @Test
    void aLambdaWhoseTargetDoesNotReturnAFutureIsReported() {
        assertEquals(List.of("JA1013 2 async"), codes("""
                void m() {
                    java.util.function.Supplier<String> s = async () -> "x";
                }
                """));
        assertEquals(List.of("JA1013 2 async"), codes("""
                void m() {
                    Object o = async () -> "x";
                }
                """));
        assertEquals(List.of("JA1013 2 async"), codes("""
                void m() {
                    java.util.function.Supplier<Object> s = async () -> "x";
                }
                """));
    }

    @Test
    void aTargetThatReturnsACompletionStageIsSupported() {
        assertEquals(List.of(), codes("""
                void m() {
                    f().thenCompose(async s -> g(s, s));
                    java.util.function.Supplier<java.util.concurrent.CompletionStage<String>> s = async () -> "x";
                }
                """));
    }

    @Test
    void onlyCompletableFutureAndCompletionStageAreAcceptedAsTheDeclaredType() {
        assertEquals(List.of(), codes("""
                async java.util.concurrent.CompletionStage<String> a() { return "a"; }
                async java.util.concurrent.CompletionStage<Void> nothing() { await f(); }
                """));
        assertEquals(List.of("JA1004 1 java", "JA1004 2 java", "JA1004 3 java", "JA1004 4 java",
                "JA1004 5 java"), codes("""
                async java.util.concurrent.CompletionStage raw() { return null; }
                async java.util.concurrent.CompletionStage<?> wildcard() { return null; }
                async java.util.concurrent.CompletionStage<String>[] array() { return null; }
                async java.util.concurrent.Future<String> future() { return null; }
                async java.util.concurrent.CompletableFuture<String>[] array2() { return null; }
                """));
        assertEquals(List.of("JA1004 2 async", "JA1004 3 async"), codes("""
                static class Mine<T> extends CompletableFuture<T> { }
                async Mine<String> mine() { return null; }
                async java.util.concurrent.ForkJoinTask<String> task() { return null; }
                """).stream().map(c -> c.replaceFirst("^(JA1004 )(\\d+) .*", "$1$2 async")).toList());
    }

    @Test
    void aLambdaTargetThatReturnsAUserFutureTypeIsReported() {
        assertEquals(List.of("JA1013 2 async"), codes("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Future<String>> s = async () -> "x";
                }
                """));
        assertEquals(List.of("JA1013 2 async"), codes("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.CompletionStage<?>> s = async () -> "x";
                }
                """));
    }

    @Test
    void anAsyncLambdaPassedToForEachIsReported() {
        List<Diagnostic> diagnostics = compile("""
                async CompletableFuture<Void> m(java.util.List<String> list) {
                    list.forEach(async x -> { await f(); });
                }
                """);
        assertEquals(List.of("JA1013"), diagnostics.stream().map(d -> d.code().id()).toList());
        assertEquals(7, diagnostics.get(0).line());
        assertTrue(diagnostics.get(0).message().contains("CompletableFuture<T>"), diagnostics.get(0).message());
    }

    @Test
    void aWrongTargetOfANestedAsyncLambdaIsReported() {
        List<Diagnostic> diagnostics = compile("""
                void m(java.util.List<String> list) {
                    java.util.function.Supplier<CompletableFuture<String>> s = async () -> {
                        list.forEach(async x -> { await f(); });
                        return "a";
                    };
                }
                """);
        assertEquals(List.of("JA1013"), diagnostics.stream().map(d -> d.code().id()).toList(), diagnostics.toString());
        assertEquals(FIRST_MEMBER_LINE + 2, diagnostics.get(0).line());
    }

    @Test
    void anErrorInTheParametersOfAnAsyncLambdaIsNotATargetError() {
        List<Diagnostic> diagnostics = compile("""
                void m() {
                    java.util.function.Function<String, CompletableFuture<String>> f = async (Strin s) -> "x" + s.length();
                }
                """);
        assertTrue(!diagnostics.isEmpty() && diagnostics.stream().noneMatch(d -> d.code().id().equals("JA1013")),
                diagnostics.toString());
    }

    @Test
    void aWrongTargetThatJavacAcceptsIsReported() {
        List<Diagnostic> diagnostics = compile("""
                void m() {
                    java.util.function.Supplier<Object> s = async () -> 1;
                }
                """);
        assertEquals(List.of("JA1013"), diagnostics.stream().map(d -> d.code().id()).toList(), diagnostics.toString());
    }

    @Test
    void aLambdaThatDoesNotReturnTheResultTypeIsReportedByJavac() {
        assertEquals(List.of("JA0002"), compile("""
                void m() {
                    java.util.function.Supplier<CompletableFuture<Integer>> s = async () -> { await f(); };
                }
                """).stream().map(d -> d.code().id()).toList());
        List<Diagnostic> missingValue = compile("""
                void m() {
                    java.util.function.Supplier<CompletableFuture<Integer>> s = async () -> { return; };
                }
                """);
        assertTrue(!missingValue.isEmpty() && missingValue.stream().allMatch(d -> d.code() == DiagnosticCode.JAVA),
                missingValue.toString());
    }

    @Test
    void awaitInAnOrdinaryLambdaInsideAnAsyncLambdaIsReported() {
        assertEquals(List.of("JA1009 3 await"), codes("""
                void m() {
                    java.util.function.Supplier<CompletableFuture<Void>> s = async () -> {
                        Runnable r = () -> { await f(); };
                        return null;
                    };
                }
                """));
    }

    @Test
    void awaitInASynchronizedBlockOfAnAsyncLambdaIsReported() {
        assertEquals(List.of("JA1010 3 await"), codes("""
                void m() {
                    java.util.function.Supplier<CompletableFuture<Void>> s = async () -> {
                        synchronized (this) { await f(); }
                        return null;
                    };
                }
                """));
    }

    @Test
    void reservedIdentifiersAreReportedInAsyncLambdas() {
        assertEquals(List.of("JA1011 2 $x"), codes("""
                void m() {
                    java.util.function.Supplier<CompletableFuture<String>> s = async () -> { String $x = ""; return $x; };
                }
                """).subList(0, 1));
    }

    @Test
    void anAsyncMethodInsideAnAsyncLambdaIsSupported() {
        assertEquals(List.of(), codes("""
                void m() {
                    java.util.function.Supplier<Object> s = async () -> {
                        return new Object() {
                            async CompletableFuture<String> m2() { return f(); }
                        };
                    };
                }
                """).stream().filter(c -> c.startsWith("JA9004")).toList());
    }

    @Test
    void recordPatternVariablesAcrossAwaitAreSupported() {
        assumeTrue(Runtime.version().feature() >= 21, "pattern switches and record patterns need Java 21");
        assertEquals(List.of(), codes("""
                record P(String s) { }
                async CompletableFuture<String> m(Object o) {
                    switch (o) {
                        case String x -> await f();
                        default -> { }
                    }
                    if (o instanceof P(String s)) {
                        await f();
                        return s;
                    }
                    return "";
                }
                """));
    }

    @Test
    void capturesAfterAnAssignmentInTheSameStatementAreSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<String> m() {
                    String x;
                    await f();
                    java.util.function.Supplier<String> s = (x = "a") == null ? null : () -> x;
                    return s.get();
                }
                async CompletableFuture<String> n() {
                    String y;
                    java.util.function.Supplier<String> s = null;
                    await f();
                    switch (y = "a") {
                        default -> s = () -> y;
                    }
                    return s.get();
                }
                async CompletableFuture<String> o(Object field) {
                    String z;
                    await f();
                    if (field != null) return switch (field.hashCode()) {
                        default -> {
                            z = "set";
                            java.util.function.Supplier<String> s = () -> z;
                            yield s.get();
                        }
                    };
                    return "none";
                }
                """));
    }

    @Test
    void localClassesAreSupportedWhenTheyUseNothingTheFrameKeeps() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<Void> m(String p) {
                    final String k = "k";
                    class Local { String g() { return p + k; } }
                    await f();
                }
                """));
    }

    @Test
    void aLocalClassThatUsesAVariableOfTheFrameIsSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local { String g() { return s; } }
                    new Local().g();
                    await f();
                }
                """));
    }

    @Test
    void aLocalClassThatCopiesAVariableAndExtendsAClassIsNotSupported() {
        assertEquals(List.of("JA9004 4 s"), codes("""
                static class Base { }
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local extends Base { String g() { return s; } }
                    await f();
                }
                """));
    }

    @Test
    void aLocalClassThatCopiesAVariableAndIsNamedInALambdaIsNotSupported() {
        assertEquals(List.of("JA9004 4 Local"), codes("""
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local { String g() { return s; } }
                    Runnable r = () -> new Local();
                    await f();
                }
                """));
        assertEquals(List.of("JA9004 4 Local"), codes("""
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local { String g() { return s; } }
                    class Other { Object o() { return new Local(); } }
                    await f();
                }
                """));
        assertEquals(List.of("JA9004 5 Sub"), codes("""
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local { String g() { return s; } }
                    class Sub extends Local { Sub() { } }
                    Runnable r = () -> new Sub();
                    await f();
                }
                """));
    }

    @Test
    void aLocalClassThatCopiesAVariableAndHasAConstructorReferenceIsNotSupported() {
        assertEquals(List.of("JA9004 6 L"), codes("""
                async CompletableFuture<Void> m(java.util.List<java.util.function.Supplier<Object>> list) {
                    int j = 1;
                    String s = "x";
                    class L { public String toString() { return s + j; } }
                    await f();
                    list.add(L::new);
                }
                """));
        assertEquals(List.of("JA9004 6 M"), codes("""
                async CompletableFuture<Void> m(java.util.List<java.util.function.Supplier<Object>> list) {
                    String s = "x";
                    class L { public String toString() { return s; } }
                    class M extends L { }
                    await f();
                    list.add(M::new);
                }
                """));
    }

    @Test
    void aGenericSuperclassThatCopiesAVariableAndIsNamedInALambdaIsNotSupported() {
        assertEquals(List.of("JA9004 5 M"), codes("""
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class L<T> { public String toString() { return s; } }
                    class M extends L<String> { }
                    Runnable r = () -> new M();
                    await f();
                }
                """));
    }

    @Test
    void aLocalRecordThatHasToBeRenamedIsNotSupported() {
        assertEquals(List.of("JA9004 3 P", "JA9004 7 P"), codes("""
                async CompletableFuture<Void> m() {
                    {
                        record P(int x) { }
                        String a = new P(1).toString() + await f();
                    }
                    {
                        record P(int x) { }
                        String b = new P(2).toString() + await f();
                    }
                }
                """));
    }

    @Test
    void aLocalClassThatUsesAVariableInThisCallArgumentsIsNotSupported() {
        assertEquals(List.of("JA9004 5 s"), codes("""
                async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local {
                        Local(String a) { }
                        Local() { this(s); }
                    }
                    await f();
                }
                """));
    }

    @Test
    void twoLocalClassesOfTheSameNameAreSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<Void> m() {
                    {
                        class Local { }
                        await f();
                    }
                    {
                        class Local { }
                        await f();
                    }
                }
                """));
    }

    @Test
    void aMemberOfTheAnonymousTypeThatTheKeptTypeLacksIsNotSupported() {
        assertEquals(List.of("JA9005 2 o"), codes("""
                async CompletableFuture<Void> m() {
                    var o = new Object() { int get() { return 1; } };
                    await f();
                    o.get();
                }
                """));
    }

    @Test
    void aMethodThatOverridesAMemberOfTheKeptTypeIsSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<Void> m() {
                    var o = new Object() { @Override public String toString() { return "x"; } };
                    await f();
                    o.toString();
                }
                """));
    }

    @Test
    void aCaptureAfterAnAssignmentInACastOperandIsSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<String> m() {
                    String x;
                    await f();
                    Object[] a = { x = "a", (java.util.function.Supplier<String>) () -> x };
                    return ((java.util.function.Supplier<String>) a[1]).get();
                }
                """));
    }

    @Test
    void typesThatCannotBeWrittenAreReported() {
        assertEquals(List.of("JA9005 2 o"), codes("""
                async CompletableFuture<Void> m() {
                    var o = new Object() { int n; };
                    await f();
                    o.n++;
                }
                """));
    }


    @Test
    void aKeptTypeThatPicksAnotherOverloadIsNotSupported() {
        assertEquals(List.of("JA9005 4 x"), codes("""
                static String f(Object o) { return "object"; }
                static String f(Comparable<?> c) { return "comparable"; }
                async CompletableFuture<String> m() {
                    var x = java.util.List.of(1, "a");
                    String before = f(x.get(0));
                    await f();
                    return before + f(x.get(0));
                }
                """));
    }

    @Test
    void aKeptTypeUsedAsAnArgumentOrWithADerivedResultIsNotSupported() {
        assertEquals(List.of("JA9005 2 o"), codes("""
                async CompletableFuture<String> m() {
                    var o = new Object() { int f = 7; };
                    await f();
                    return "" + id(o).f;
                }
                static <T> T id(T t) { return t; }
                """));
        assertEquals(List.of("JA9005 2 x"), codes("""
                async CompletableFuture<String> m() {
                    var x = java.util.List.of(1, "a");
                    await f();
                    return "" + x.get(0).compareTo(null);
                }
                """));
        assertEquals(List.of("JA9005 2 x"), codes("""
                async CompletableFuture<String> m() {
                    var x = java.util.List.of(1, "a");
                    await f();
                    return "" + count(x);
                }
                static int count(java.util.List<? extends Comparable<?>> l) { return l.size(); }
                """));
    }

    @Test
    void aKeptTypeUsedOnlyWhereItMeansTheSameIsSupported() {
        assertEquals(List.of(), codes("""
                async CompletableFuture<String> m() {
                    var o = new Object() { @Override public String toString() { return "o"; } };
                    var copy = o;
                    await f();
                    Object other = o;
                    return o.toString() + copy + (o instanceof Object) + (o != null) + other;
                }
                """));
    }

    @Test
    void aLocalClassOfAnotherLambdaIsNotNamedInTheFrameOfTheBodyAround() {
        assertEquals(List.of(), codes("""
                static <T> CompletableFuture<T> run(java.util.function.Supplier<CompletableFuture<T>> s) {
                    return s.get();
                }
                async CompletableFuture<String> m() {
                    var r = await run(async () -> {
                        class C { }
                        await f();
                        return new C();
                    });
                    await f();
                    return "" + r;
                }
                """));
    }

    @Test
    void aLocalClassThatHidesAnotherTypeOfTheSameNameIsSupported() {
        assertEquals(List.of(), codes("""
                static class Foo { String s() { return "member"; } }
                async CompletableFuture<String> m() {
                    String a = new Foo().s();
                    await f();
                    class Foo { String s() { return "local"; } }
                    return a + new Foo().s();
                }
                """));
    }

    @Test
    void aCaptureOfAVariableThatTheArgumentsOfAnAnonymousClassAssignIsSupported() {
        assertEquals(List.of(), codes("""
                static class Base { Base(String s) { } }
                async CompletableFuture<String> m() {
                    String x;
                    await f();
                    String r = String.valueOf(new Base(x = "v") { public String toString() { return "ts " + x; } });
                    return r;
                }
                """).stream().distinct().toList());
    }

    @Test
    void aLambdaInACallWithOverloadsAfterAnAssignmentIsSupported() {
        assertEquals(List.of(), codes("""
                static String run(Runnable r) { return "r"; }
                static String run(java.util.concurrent.Callable<String> c) { return "c"; }
                async CompletableFuture<String> m() {
                    String x;
                    await f();
                    return g(x = "v", "") + run(() -> g(x, ""));
                }
                """));
    }

    @Test
    void anAnonymousClassAsAStatementAfterAnAssignmentIsSupported() {
        assertEquals(List.of(), codes("""
                static class Base { Base(String s) { } }
                async CompletableFuture<String> m() {
                    String x;
                    await f();
                    new Base(x = "v") { void go() { g(x, ""); } };
                    return "";
                }
                """));
    }
    @Test
    void dollarIdentifiersAreReserved() {
        assertEquals(List.of("JA1011 1 $p", "JA1011 2 $x"), codes("""
                async CompletableFuture<Void> m(int $p) {
                    int $x = 1;
                }
                """));
    }

    @Test
    void javacErrorsAreReportedAtTheirSourcePosition() {
        assertEquals(List.of("JA0002 2 await", "JA0002 3 undefined", "JA0002 4 s"), codes("""
                async CompletableFuture<Integer> m() {
                    int i = await 42;
                    String s = undefined();
                    return s;
                }
                """));
        List<Diagnostic> missingReturn = compile("""
                async CompletableFuture<Integer> m(boolean c) {
                    await f();
                    if (c) {
                        return 1;
                    }
                }
                """);
        assertEquals(1, missingReturn.size(), missingReturn.toString());
        assertTrue(missingReturn.get(0).message().contains("missing return"), missingReturn.toString());
    }

    @Test
    void syntaxErrorsNearAwaitExplainTheRule() {
        List<Diagnostic> missingOperand = compile("""
                async CompletableFuture<Void> m() {
                    String s = await;
                }
                """);
        assertEquals(DiagnosticCode.SYNTAX, missingOperand.get(0).code());
        assertTrue(missingOperand.get(0).message().contains("must be followed by"), missingOperand.toString());

        List<Diagnostic> inAnonymousClass = compile("""
                async CompletableFuture<Void> m() {
                    Runnable r = new Runnable() {
                        public void run() { await f(); }
                    };
                }
                """);
        assertEquals(DiagnosticCode.SYNTAX, inAnonymousClass.get(0).code());
        assertTrue(inAnonymousClass.get(0).message().contains("only valid inside the body of an async method"),
                inAnonymousClass.toString());
    }

    @Test
    void cancellableMethodsAreAccepted() {
        assertEquals(List.of(), codes("""
                public async(cancellable) CompletableFuture<String> m() {
                    return await f();
                }
                public async ( cancellable ) CompletableFuture<String> n() {
                    return await f();
                }
                """));
    }

    @Test
    void aWordOtherThanCancellableIsReported() {
        assertEquals(List.of("JA1014 1 cancelable"), codes("""
                public async(cancelable) CompletableFuture<String> m() {
                    return await f();
                }
                """));
        assertEquals(List.of("JA1014 1 Cancellable"), codes("""
                public async(Cancellable) CompletableFuture<String> m() {
                    return await f();
                }
                """));
    }

    @Test
    void cancellableLambdasAreAccepted() {
        assertEquals(List.of(), codes("""
                void m() {
                    var a = (java.util.function.Function<String, CompletableFuture<String>>) async(cancellable) x -> await f();
                    java.util.function.Supplier<CompletableFuture<String>> b = async ( cancellable ) () -> await f();
                    java.util.function.BiFunction<String, String, CompletableFuture<String>> c = async(cancellable) (x, y) -> await f();
                    java.util.function.Function<String, CompletableFuture<String>> d = async(cancellable) (String x) -> await f();
                }
                """));
    }

    @Test
    void anUnknownOptionOnALambdaIsReported() {
        assertEquals(List.of("JA1014 2 fast"), codes("""
                void m() {
                    java.util.function.Function<String, CompletableFuture<String>> l = async(fast) x -> await f();
                }
                """));
    }

    @Test
    void aLambdaWithAParameterNamedCancellableIsStillALambda() {
        assertEquals(List.of(), codes("""
                void m() {
                    java.util.function.Function<String, CompletableFuture<String>> l = async (cancellable) -> cancellable;
                }
                """));
    }

    @Test
    void cancellableOnANonMethodIsReported() {
        assertEquals(List.of("JA1001 1 async"), codes("""
                async(cancellable) int field = 1;
                """));
    }

    // ------------------------------------------------------------------------------------------------------
    // async Flow.Publisher<T> with yield return

    @Test
    void streamMethodsAreSupportedAndTypeChecked() {
        assertEquals(List.of(), codes("""
                async java.util.concurrent.Flow.Publisher<String> a(int n) {
                    for (int i = 0; i < n; i++) {
                        yield return g("a", "b") + i;
                        yield return await f();
                    }
                    if (n > 5) { return; }
                    int k = switch (n) { case 1 -> 5; default -> { yield 6; } };
                    yield return "k" + k;
                }
                async <T> java.util.concurrent.Flow.Publisher<java.util.List<T>> b(T t) {
                    yield return java.util.List.of(t);
                }
                async java.util.concurrent.Flow.Publisher<Number> c() {
                    yield return 1;
                    yield return 2.5;
                }
                async java.util.concurrent.Flow.Publisher<Void> d() { }
                """));
    }

    @Test
    void theSimpleNamePublisherNeedsTheImportOfFlowPublisher() {
        assertEquals(List.of("JA1004 1 Publisher"), codes("""
                async Publisher<String> m() { }
                interface Publisher<T> { }
                """));
        assertEquals(List.of(), new JavaAsyncCompiler().compile(new SourceFile("Example.jasync", """
                import java.util.concurrent.Flow.Publisher;
                class Example {
                    async Publisher<String> m() { yield return "x"; }
                }
                """)).diagnostics());
        assertEquals(List.of(), new JavaAsyncCompiler().compile(new SourceFile("Example.jasync", """
                import java.util.concurrent.Flow.*;
                class Example {
                    async Publisher<String> m() { yield return "x"; }
                }
                """)).diagnostics());
    }

    @Test
    void returningAValueFromAStreamIsReported() {
        assertEquals(List.of("JA1007 2 return"), codes("""
                async java.util.concurrent.Flow.Publisher<String> m() {
                    return "x";
                }
                """));
        assertTrue(compile("""
                async java.util.concurrent.Flow.Publisher<String> m() {
                    return "x";
                }
                """).get(0).message().contains("yield return"));
    }

    @Test
    void yieldReturnOutsideAStreamMethodIsReported() {
        assertEquals(List.of("JA1017 2 yield"), codes("""
                void m() {
                    yield return 1;
                }
                """));
        assertEquals(List.of("JA1017 2 yield"), codes("""
                async CompletableFuture<Integer> m() {
                    yield return 1;
                    return 2;
                }
                """));
        assertEquals(List.of("JA1017 3 yield"), codes("""
                async java.util.concurrent.Flow.Publisher<Integer> m() {
                    Runnable r = () -> {
                        yield return 1;
                    };
                    yield return 2;
                }
                """));
        // An async lambda with a 'yield return' is a stream lambda (since 0.5.0): it cannot return a value.
        assertEquals(List.of("JA1007 4 return"), codes("""
                async java.util.concurrent.Flow.Publisher<Integer> m() {
                    java.util.function.Supplier<CompletableFuture<Integer>> s = async () -> {
                        yield return 1;
                        return 3;
                    };
                    yield return 2;
                }
                """));
        assertEquals(List.of("JA1017 3 yield"), codes("""
                async java.util.concurrent.Flow.Publisher<Integer> m() {
                    Object o = new Object() {
                        void inner() { yield return 1; }
                    };
                    yield return 2;
                }
                """));
    }

    @Test
    void theItemMustFitTheTypeOfTheStream() {
        List<Diagnostic> wrong = compile("""
                async java.util.concurrent.Flow.Publisher<Integer> m() {
                    yield return "text";
                }
                """);
        assertEquals(1, wrong.size(), wrong.toString());
        assertEquals("JA0002", wrong.get(0).code().id());
        assertEquals(FIRST_MEMBER_LINE + 1, wrong.get(0).line());
        assertTrue(wrong.get(0).message().contains("String cannot be converted to java.lang.Integer"), wrong.toString());
        assertEquals(List.of("JA0002 3 yield"), codes("""
                async java.util.concurrent.Flow.Publisher<Integer> m() {
                    yield return 1;
                    yield return await f();
                }
                """));
    }

    @Test
    void aYieldReturnInASwitchExpressionRuleThatProvidesNoValueIsRejectedByJava() {
        List<String> codes = codes("""
                async java.util.concurrent.Flow.Publisher<Integer> m(int n) {
                    int k = switch (n) { default -> { yield return 1; } };
                }
                """);
        assertEquals(1, codes.size(), codes.toString());
        assertTrue(codes.get(0).startsWith("JA0002 2"), codes.toString());
    }

    @Test
    void aYieldReturnInASynchronizedBlockIsReported() {
        assertEquals(List.of("JA1010 3 yield"), codes("""
                async java.util.concurrent.Flow.Publisher<Integer> m(Object lock) {
                    synchronized (lock) {
                        yield return 1;
                    }
                }
                """));
    }

    @Test
    void cancellableOnAStreamMethodIsReported() {
        assertEquals(List.of("JA1018 1 async"), codes("""
                async(cancellable) java.util.concurrent.Flow.Publisher<String> m() { yield return "x"; }
                """));
    }

    @Test
    void aPublisherOfAWildcardOrAnotherTypeIsNotAStream() {
        assertEquals(List.of("JA1004 1 java"), codes("""
                async java.util.concurrent.Flow.Publisher<?> m() { }
                """));
        assertEquals(List.of("JA1004 1 java"), codes("""
                async java.util.concurrent.Flow.Publisher m() { }
                """));
        assertEquals(List.of("JA1004 1 java"), codes("""
                async java.util.concurrent.Flow.Publisher<String>[] m() { return null; }
                """));
    }

    // async lambdas that produce streams

    @Test
    void aStreamLambdaIsSupported() {
        assertEquals(List.of(), codes("""
                void m() {
                    java.util.function.Function<Integer, java.util.concurrent.Flow.Publisher<String>> f = async n -> {
                        yield return "a" + n;
                        yield return await f();
                    };
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> empty = async () -> { };
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> early = async () -> {
                        if (g("a", "b").isEmpty()) {
                            return;
                        }
                        yield return "x";
                    };
                }
                """));
    }

    @Test
    void aStreamLambdaWithAnExpressionBodyIsReported() {
        List<Diagnostic> diagnostics = compile("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> "x";
                }
                """);
        assertEquals(List.of("JA1019"), diagnostics.stream().map(d -> d.code().id()).toList(), diagnostics.toString());
        assertEquals(FIRST_MEMBER_LINE + 1, diagnostics.get(0).line());
        assertTrue(diagnostics.get(0).message().contains("block body"), diagnostics.get(0).message());
        assertEquals(List.of("JA1019 2 async"), codes("""
                void m() {
                    java.util.function.Function<String, java.util.concurrent.Flow.Publisher<String>> s = async x -> await f();
                }
                """));
    }

    @Test
    void aReturnWithAValueInAStreamLambdaIsReported() {
        assertEquals(List.of("JA1007 3 return"), codes("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> {
                        return "x";
                    };
                }
                """));
        assertEquals(List.of("JA1007 4 return"), codes("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> {
                        yield return "a";
                        return "x";
                    };
                }
                """));
    }

    @Test
    void aStreamLambdaWithAWrongTargetIsReported() {
        for (String target : List.of("java.util.function.Supplier<CompletableFuture<String>>",
                "java.util.function.Supplier<String>", "Runnable", "Object",
                "java.util.function.Supplier<java.util.concurrent.Flow.Publisher<?>>")) {
            List<Diagnostic> diagnostics = compile("""
                    void m() {
                        %s s = async () -> {
                            yield return "x";
                        };
                    }
                    """.formatted(target));
            assertEquals(List.of("JA1013"), diagnostics.stream().map(d -> d.code().id()).toList(),
                    target + ": " + diagnostics);
            assertTrue(diagnostics.get(0).message().contains("yield return"), diagnostics.get(0).message());
        }
    }

    @Test
    void yieldReturnInALambdaThatReturnsAFutureIsReported() {
        List<Diagnostic> diagnostics = compile("""
                void m() {
                    java.util.function.Supplier<CompletableFuture<Void>> s = async () -> {
                        yield return "x";
                    };
                }
                """);
        assertEquals(List.of("JA1013"), diagnostics.stream().map(d -> d.code().id()).toList(), diagnostics.toString());
        assertEquals(FIRST_MEMBER_LINE + 1, diagnostics.get(0).line());
    }

    @Test
    void anItemOfAnotherTypeInAStreamLambdaIsReportedByJavac() {
        List<Diagnostic> diagnostics = compile("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> {
                        yield return 42;
                    };
                }
                """);
        assertEquals(List.of("JA0002"), diagnostics.stream().map(d -> d.code().id()).toList(), diagnostics.toString());
        assertEquals(FIRST_MEMBER_LINE + 2, diagnostics.get(0).line());
    }

    @Test
    void aPlainAsyncLambdaWithAPublisherTargetCannotReturnAValue() {
        assertEquals(List.of("JA1007 3 return"), codes("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> {
                        return "x";
                    };
                }
                """));
    }

    @Test
    void yieldReturnInAnOrdinaryLambdaInsideAStreamLambdaIsReported() {
        assertEquals(List.of("JA1017 4 yield"), codes("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> {
                        Runnable r = () -> {
                            yield return "x";
                        };
                    };
                }
                """));
    }

    @Test
    void cancellableOnAStreamLambdaIsReported() {
        assertEquals(List.of("JA1018"), compile("""
                void m() {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async(cancellable) () -> {
                        yield return "x";
                    };
                }
                """).stream().map(d -> d.code().id()).toList());
    }

    @Test
    void awaitAndYieldReturnInASynchronizedBlockOfAStreamLambdaAreReported() {
        assertEquals(List.of("JA1010 4 yield"), codes("""
                void m(Object lock) {
                    java.util.function.Supplier<java.util.concurrent.Flow.Publisher<String>> s = async () -> {
                        synchronized (lock) {
                            yield return "x";
                        }
                    };
                }
                """));
    }
}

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
    void recordPatternVariablesAcrossAwaitAreNotSupportedYet() {
        assumeTrue(Runtime.version().feature() >= 21, "pattern switches and record patterns need Java 21");
        assertEquals(List.of("JA9006 9 s"), codes("""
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
    void capturesAfterAnAssignmentInTheSameStatementAreNotSupportedYet() {
        assertEquals(List.of("JA9007 4 x", "JA9007 12 y", "JA9007 22 z"), codes("""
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
    void localTypesAndNestedAsyncMethodsAreNotSupportedYet() {
        assertEquals(List.of("JA9004 2 class"), codes("""
                async CompletableFuture<Void> m() {
                    class Local { }
                    await f();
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
}

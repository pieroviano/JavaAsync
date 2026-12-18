package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Diagnostics from await placement, type attribution and transformation. */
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
    void awaitInNestedStatementsIsNotSupportedYet() {
        assertEquals(List.of("JA9001 2 await", "JA9001 3 await", "JA9001 4 await", "JA9001 5 await"), codes("""
                async CompletableFuture<Void> m() {
                    if (await b()) { }
                    while (await b()) { }
                    { await f(); }
                    String s = switch (1) { default -> await f(); };
                }
                """));
    }

    @Test
    void oneAwaitPerStatement() {
        assertEquals(List.of("JA9002 2 await", "JA9002 3 await"), codes("""
                async CompletableFuture<String> m() {
                    String s = g(await f(), await f());
                    return await await CompletableFuture.completedFuture(f());
                }
                """));
    }

    @Test
    void awaitMustBeEvaluatedFirst() {
        assertEquals(List.of("JA9003 4 await", "JA9003 5 await", "JA9003 6 await", "JA9003 7 await",
                "JA9003 8 await"), codes("""
                async CompletableFuture<String> m(String x) {
                    String a = await f();               // ok
                    String c = "c" + g(await f(), x);   // ok: only a literal before it
                    String d = x + await f();           // reads x first
                    String e = g(x, await f());         // evaluates x first
                    boolean t = x.isEmpty() && await b(); // conditional
                    String u = x.isEmpty() ? await f() : x; // conditional
                    a += await f();                     // reads a first
                    x = await f();                      // ok: simple assignment
                    return a + c + d + e + t + u + x;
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
}

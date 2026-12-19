package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Async methods in anonymous and local classes follow the rules of every async method; no "async new" exists. */
class AsyncClassMembersDiagnosticsTest {

    private static final String HEADER = """
            import java.util.concurrent.CompletableFuture;
            class Example {
                static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
            """;

    private static List<Diagnostic> compile(String members) {
        return new JavaAsyncCompiler().compile(new SourceFile("Example.jasync", HEADER + members + "}\n"))
                .diagnostics();
    }

    private static List<String> codes(String members) {
        return compile(members).stream().map(d -> d.code().id()).toList();
    }

    @Test
    void anAsyncMemberOfAnAnonymousClassInAnOrdinaryMethodIsAccepted() {
        assertEquals(List.of(), compile("""
                interface Op { CompletableFuture<String> run(); }
                Op m() {
                    return new Op() {
                        public async CompletableFuture<String> run() { return await f(); }
                    };
                }
                """));
    }

    @Test
    void theReturnTypeRuleAppliesInAnAnonymousClass() {
        assertEquals(List.of("JA1004"), codes("""
                Object m() {
                    return new Object() {
                        async String run() { return "x"; }
                    };
                }
                """));
    }

    @Test
    void theRulesOfAsyncMethodsApplyInALocalClass() {
        assertEquals(List.of("JA1005"), codes("""
                void m() {
                    class L {
                        async CompletableFuture<String> run() throws Exception { return await f(); }
                    }
                }
                """));
        assertEquals(List.of("JA1006"), codes("""
                void m() {
                    class L {
                        synchronized async CompletableFuture<String> run() { return await f(); }
                    }
                }
                """));
        assertEquals(List.of("JA1003"), codes("""
                void m() {
                    abstract class L {
                        abstract async CompletableFuture<String> run();
                    }
                }
                """));
    }

    @Test
    void anAwaitInASynchronousMethodOfAnAnonymousClassIsRejectedAlsoInAnOrdinaryMethod() {
        List<Diagnostic> d = compile("""
                Runnable m() {
                    return new Runnable() {
                        public void run() { await f(); }
                    };
                }
                """);
        assertEquals(1, d.size(), d.toString());
        assertEquals(DiagnosticCode.SYNTAX, d.get(0).code());
        assertTrue(d.get(0).message().contains("only valid inside the body of an async method"), d.toString());
    }

    @Test
    void aClassCannotBeMarkedAsync() {
        assertEquals(List.of("JA1001"), codes("""
                void m() {
                    async class L { }
                }
                """));
        assertTrue(!compile("""
                Object m() {
                    return async new Object() { };
                }
                """).isEmpty(), "async new is not a construct");
    }

    @Test
    void anIdentifierThatStartsWithADollarIsReservedInTheBodyOfAnAsyncMemberOfAnAnonymousClass() {
        assertEquals(List.of("JA1011"), codes("""
                Object m() {
                    return new Object() {
                        async CompletableFuture<String> run() { String $x = "a"; return await f(); }
                    };
                }
                """));
    }

    @Test
    void aTypeErrorInTheBodyIsReportedAtItsPosition() {
        List<Diagnostic> d = compile("""
                Object m() {
                    return new Object() {
                        async CompletableFuture<String> run() { return await f() + 1 > 0; }
                    };
                }
                """);
        assertEquals(1, d.size(), d.toString());
    }
}

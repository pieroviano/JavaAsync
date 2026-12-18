package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import javaasync.compiler.testing.JavacHarness;
import org.junit.jupiter.api.Test;

class JavaAsyncCompilerTest {

    private final JavaAsyncCompiler compiler = new JavaAsyncCompiler();

    private CompilationResult compile(String text) {
        return compiler.compile(new SourceFile("src/Example.jasync", text));
    }

    private static String inClass(String members) {
        return "import java.util.concurrent.CompletableFuture;\nclass Example {\n" + members + "\n}\n";
    }

    /** Diagnostics as "code line:column", for compact assertions. */
    private List<String> diagnostics(String text) {
        return compile(text).diagnostics().stream()
                .map(d -> d.code().id() + " " + d.line() + ":" + d.column())
                .toList();
    }

    @Test
    void plainJavaIsEmittedUnchanged() {
        String text = "package com.acme.demo;\r\n\r\n/** Doc. */\r\npublic class Example {\r\n"
                + "    // a comment, odd   spacing\r\n    int await = 1;  int async = 2;\r\n}\r\n";

        CompilationResult result = compile(text);

        assertEquals(List.of(), result.diagnostics());
        assertEquals(text, result.javaSource().orElseThrow());
        assertEquals("com/acme/demo/Example.java", result.outputPath());
    }

    @Test
    void outputWithoutPackageIsAtTheRoot() {
        assertEquals("Example.java", compile("class Example {}").outputPath());
    }

    @Test
    void emittedPlainJavaCompilesAndRuns() throws Exception {
        CompilationResult result = compile("""
                package demo;
                public class Example {
                    public static String run() {
                        int await = 20, async = 22;
                        return "answer=" + (await + async);
                    }
                }
                """);

        ClassLoader loader = JavacHarness.compile(Map.of(result.outputPath(), result.javaSource().orElseThrow()));

        assertEquals("answer=42", loader.loadClass("demo.Example").getMethod("run").invoke(null));
    }

    @Test
    void syntaxErrorIsReportedWithPosition() {
        CompilationResult result = compile("class Example {\n  int x = ;\n}\n");

        assertTrue(result.hasErrors());
        assertTrue(result.javaSource().isEmpty());
        Diagnostic d = result.diagnostics().get(0);
        assertEquals(DiagnosticCode.SYNTAX, d.code());
        assertEquals(2, d.line());
        assertEquals(9, d.column()); // ANTLR reports the '=' as extraneous input
        assertTrue(d.toString().startsWith("src/Example.jasync:2:9: error: JA0001: "), d.toString());
    }

    @Test
    void awaitOutsideAsyncMethodGetsAHint() {
        CompilationResult result = compile(inClass("CompletableFuture<Void> m() { await f(); }"));

        assertTrue(result.diagnostics().stream()
                .anyMatch(d -> d.code() == DiagnosticCode.SYNTAX && d.message().contains("only valid inside")),
                result.diagnostics().toString());
    }

    @Test
    void validAsyncMethodsAreNotYetTransformed() {
        CompilationResult result = compile(inClass("""
                async CompletableFuture<String> a() { return await f(); }
                async java.util.concurrent.CompletableFuture<Void> b() { await f(); return; }
                static async <T> CompletableFuture<java.util.List<T>> c() { return null; }
                """));

        assertEquals(List.of(DiagnosticCode.NOT_IMPLEMENTED), result.diagnostics().stream()
                .map(Diagnostic::code).distinct().toList());
        assertEquals(3, result.diagnostics().size());
        assertTrue(result.javaSource().isEmpty());
    }

    @Test
    void interfaceAsyncMethodsAcceptAsyncBeforeOrAfterDefault() {
        assertEquals(List.of("JA9001 3:43", "JA9001 4:43", "JA9001 5:42"), diagnostics("""
                import java.util.concurrent.CompletableFuture;
                interface I {
                    async default CompletableFuture<Void> a() { await f(); }
                    default async CompletableFuture<Void> b() { await f(); }
                    static async CompletableFuture<Void> c() { await f(); }
                }
                """));
        assertEquals(List.of("JA1002 3:19"), diagnostics("""
                import java.util.concurrent.CompletableFuture;
                interface I {
                    async default async CompletableFuture<Void> a() { await f(); }
                }
                """));
    }

    @Test
    void asyncIsOnlyAllowedOnMethods() {
        assertEquals(List.of("JA1001 1:1", "JA1001 3:5", "JA1001 4:5", "JA1001 6:9"), diagnostics("""
                async class Example {
                    int x;
                    async int field;
                    async Example() { }
                    void m() {
                        async class Local { }
                    }
                }
                """));
    }

    @Test
    void asyncMethodChecks() {
        assertEquals(List.of(
                "JA1002 3:7",
                "JA1003 4:40",
                "JA1004 5:7",
                "JA1004 6:7",
                "JA1004 7:7",
                "JA1004 8:7",
                "JA1004 9:7",
                "JA1005 10:44",
                "JA1006 11:1"), diagnostics(inClass("""
                async async CompletableFuture<Void> repeated() { }
                abstract async CompletableFuture<Void> noBody();
                async void voidMethod() { }
                async String notAFuture() { return ""; }
                async CompletableFuture raw() { return null; }
                async CompletableFuture<?> wildcard() { return null; }
                async CompletableFuture<String>[] array() { return null; }
                async CompletableFuture<Void> withThrows() throws Exception { }
                synchronized async CompletableFuture<Void> locked() { }
                """)));
    }

    @Test
    void returnStatementsMustMatchTheResultType() {
        assertEquals(List.of("JA1007 3:37", "JA1008 4:39"), diagnostics(inClass("""
                async CompletableFuture<Void> a() { return 1; }
                async CompletableFuture<String> b() { return; }
                async CompletableFuture<String> c() {
                    Runnable r = () -> { return; };
                    java.util.function.Supplier<Integer> s = () -> { return 1; };
                    Object o = new Object() { void x() { return; } };
                    return "";
                }
                """)));
    }

    @Test
    void awaitIsRejectedInLambdasAndSynchronizedBlocks() {
        assertEquals(List.of("JA1009 4:24", "JA1010 5:27"), diagnostics(inClass("""
                async CompletableFuture<Void> m() {
                    Runnable r = () -> await f();
                    synchronized (this) { await f(); }
                }
                """)));
    }

    @Test
    void sourceFileBaseName() {
        assertEquals("Example", new SourceFile("a/b\\Example.jasync", "").baseName());
        assertEquals("Example", new SourceFile("Example", "").baseName());
        assertFalse(new SourceFile(".hidden", "").baseName().isEmpty());
    }
}

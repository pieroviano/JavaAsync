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
    void valuesOfInaccessibleClassesAreKeptAsTheNearestTypeThatCanBeWritten() {
        // A private class of another top-level class can be held, but not named, in Example.
        String text = """
                import java.util.concurrent.CompletableFuture;
                class Example {
                    async CompletableFuture<String> m() {
                        var s = Other.make();
                        await CompletableFuture.completedFuture(1);
                        return String.valueOf(s) + concat(Other.make(), await m());
                    }
                    static String concat(Object a, String b) { return a + b; }
                }
                class Other {
                    private static class Secret { }
                    static Secret make() { return new Secret(); }
                }
                """;
        // Kept as the nearest type that can be written, Object, whose members are all that the code uses.
        assertEquals(List.of(), diagnostics(text));
        CompilationResult result = compile(text);
        JavacHarness.compile(Map.of(result.outputPath(), result.javaSource().orElseThrow()));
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
    void validAsyncMethodsAreTransformedToPlainJava() {
        CompilationResult result = compile(inClass("""
                static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                async CompletableFuture<String> a() { return await f(); }
                async java.util.concurrent.CompletableFuture<Void> b() { await f(); return; }
                static async <T> CompletableFuture<java.util.List<T>> c() { return null; }
                """));

        assertEquals(List.of(), result.diagnostics());
        String java = result.javaSource().orElseThrow();
        assertFalse(java.contains("async CompletableFuture") || java.contains("async java."), java);
        assertFalse(java.contains("await f()"), java);
        JavacHarness.compile(Map.of(result.outputPath(), java));
    }

    @Test
    void generatedCodeIsUnaffectedByUserTypesNamedLikeJavaLangTypes() {
        CompilationResult result = compile(inClass("""
                static class Runnable { }
                static class Throwable { }
                static class IllegalStateException { }
                static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                async CompletableFuture<String> a() { return await f(); }
                """));

        assertEquals(List.of(), result.diagnostics());
        JavacHarness.compile(Map.of(result.outputPath(), result.javaSource().orElseThrow()));
    }

    @Test
    void outputIsDeterministic() {
        String text = inClass("""
                static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                async CompletableFuture<Integer> a(int n) { String s = await f(); return s.length() + n; }
                """);

        assertEquals(compile(text).javaSource().orElseThrow(), compile(text).javaSource().orElseThrow());
    }

    @Test
    void interfaceAsyncMethodsAcceptAsyncBeforeOrAfterDefault() {
        assertEquals(List.of(), diagnostics("""
                import java.util.concurrent.CompletableFuture;
                interface I {
                    static CompletableFuture<Void> f() { return CompletableFuture.completedFuture(null); }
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
    void typesOfTheSourcePathAreUsedAndTheirErrorsReportedAtTheirFile(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws java.io.IOException {
        java.nio.file.Path pkg = java.nio.file.Files.createDirectories(root.resolve("demo"));
        java.nio.file.Files.writeString(pkg.resolve("Helper.java"),
                "package demo;\npublic class Helper { public static int one() { return 1; } }\n");
        String text = "package demo;\nimport java.util.concurrent.CompletableFuture;\npublic class Example {\n"
                + "    async CompletableFuture<Integer> m() { return await CompletableFuture.completedFuture(Helper.one()); }\n}\n";
        SourceFile source = new SourceFile("src/Example.jasync", text);

        assertFalse(compiler.compile(List.of(source), CompilerOptions.defaults()).get(0).diagnostics().isEmpty(),
                "Helper is not known without the source path");
        CompilationResult result = compiler.compile(List.of(source),
                new CompilerOptions(List.of(), List.of(root))).get(0);
        assertEquals(List.of(), result.diagnostics());
        assertTrue(result.javaSource().isPresent());

        java.nio.file.Files.writeString(pkg.resolve("Helper.java"),
                "package demo;\npublic class Helper { public static int one() { return \"x\"; } }\n");
        List<Diagnostic> errors = compiler.compile(List.of(source),
                new CompilerOptions(List.of(), List.of(root))).get(0).diagnostics();
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).message().contains("incompatible types"), errors.toString());
    }

    @Test
    void sourceFileBaseName() {
        assertEquals("Example", new SourceFile("a/b\\Example.jasync", "").baseName());
        assertEquals("Example", new SourceFile("Example", "").baseName());
        assertFalse(new SourceFile(".hidden", "").baseName().isEmpty());
    }
}

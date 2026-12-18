package javaasync.compiler.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path temp;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String... args) {
        return Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private Path write(String relative, String text) throws IOException {
        Path file = temp.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void translatesDirectoryIntoPackageLayout() throws IOException {
        String a = "package com.acme;\nclass A { }\n";
        write("src/x/A.jasync", a);
        write("src/B.jasync", "class B { }\n");
        write("src/Ignored.java", "this is not compiled");
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), temp.resolve("src").toString()), stderr());

        assertEquals(a, Files.readString(outDir.resolve("com/acme/A.java")));
        assertTrue(Files.exists(outDir.resolve("B.java")));
        assertFalse(Files.exists(outDir.resolve("Ignored.java")));
    }

    @Test
    void explicitFilesAreAcceptedWithAnyExtension() throws IOException {
        Path file = write("C.txt", "class C { }\n");
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), file.toString()), stderr());

        assertTrue(Files.exists(outDir.resolve("C.java")));
    }

    @Test
    void errorsAreReportedAndNothingIsWritten() throws IOException {
        Path good = write("src/Good.jasync", "class Good { }\n");
        Path bad = write("src/Bad.jasync", "class Bad {\n  async int x;\n}\n");
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_COMPILE_ERRORS, run("-d", outDir.toString(), good.toString(), bad.toString()));

        assertTrue(stderr().contains(bad + ":2:3: error: JA1001: "), stderr());
        assertTrue(stderr().contains("\n  async int x;" + System.lineSeparator() + "  ^"), stderr());
        assertTrue(stderr().contains("1 error"), stderr());
        assertFalse(Files.exists(outDir));
    }

    @Test
    void conflictingOutputsAreAnError() throws IOException {
        write("one/Same.jasync", "class Same { }\n");
        write("two/Same.jasync", "class Same { }\n");

        assertEquals(Main.EXIT_COMPILE_ERRORS, run("-d", temp.resolve("out").toString(), temp.toString()));

        assertTrue(stderr().contains("both generate Same.java"), stderr());
    }

    @Test
    void classPathIsUsedToResolveTypes() throws IOException {
        Path file = write("Uses.jasync", """
                import java.util.concurrent.CompletableFuture;
                class Uses {
                    async CompletableFuture<Integer> m() {
                        return await CompletableFuture.completedFuture(javaasync.compiler.cli.Main.EXIT_OK);
                    }
                }
                """);
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_COMPILE_ERRORS, run("-d", outDir.toString(), file.toString()));
        assertTrue(stderr().contains("JA0002"), stderr());

        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), "-cp", "target/classes", file.toString()), stderr());
        assertTrue(Files.exists(outDir.resolve("Uses.java")));
    }

    @Test
    void usageErrors() {
        assertEquals(Main.EXIT_USAGE, run());
        assertEquals(Main.EXIT_USAGE, run("x.jasync"));
        assertEquals(Main.EXIT_USAGE, run("-d"));
        assertEquals(Main.EXIT_USAGE, run("-d", "out", "--bogus"));
        assertEquals(Main.EXIT_USAGE, run("-d", "out", "-cp"));
        assertEquals(Main.EXIT_USAGE, run("-d", "out", "-encoding", "no-such-charset", "x.jasync"));
        assertEquals(Main.EXIT_USAGE, run("-d", "out", temp.resolve("missing.jasync").toString()));
        assertEquals(Main.EXIT_USAGE, run("-d", "out", temp.toString()));
        assertTrue(stderr().contains("no .jasync files found"), stderr());
    }

    @Test
    void help() {
        assertEquals(Main.EXIT_OK, run("--help"));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("Usage: javaasync"));
    }

    @Test
    void version() {
        assertEquals(Main.EXIT_OK, run("--version"));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("javaasync "));
    }

    @Test
    void encodingAppliesToInputAndOutput() throws IOException {
        String text = "class L { String s = \"\u00e9t\u00e9\"; }\n";
        Path file = temp.resolve("L.jasync");
        Files.writeString(file, text, StandardCharsets.ISO_8859_1);
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), "-encoding", "ISO-8859-1", file.toString()),
                stderr());

        assertEquals(text, Files.readString(outDir.resolve("L.java"), StandardCharsets.ISO_8859_1));
    }

    /** End to end: the command line's output compiles with javac and runs. */
    @Test
    void generatedFilesCompileAndRun() throws Exception {
        write("src/app/Greeter.jasync", """
                package app;

                import java.util.concurrent.CompletableFuture;

                public class Greeter {
                    public async CompletableFuture<String> greet(CompletableFuture<String> name) {
                        String greeting = "Hello";
                        for (int i = 0; i < 2; i++) {
                            greeting += ", " + await name;
                        }
                        return greeting;
                    }
                }
                """);
        Path outDir = temp.resolve("out");
        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), temp.resolve("src").toString()), stderr());

        Path classes = temp.resolve("classes");
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "--release", "17", "-Xlint:all", "-Werror", "-d",
                classes.toString(), outDir.resolve("app/Greeter.java").toString()));
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
                new java.net.URL[] {classes.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> type = loader.loadClass("app.Greeter");
            Object greeter = type.getConstructor().newInstance();
            java.util.concurrent.CompletableFuture<String> name = new java.util.concurrent.CompletableFuture<>();
            Object result = type.getMethod("greet", java.util.concurrent.CompletableFuture.class)
                    .invoke(greeter, name);
            name.complete("World");
            assertEquals("Hello, World, World", ((java.util.concurrent.CompletableFuture<?>) result)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static final String ASYNC_SOURCE = """
            package app;

            import java.util.concurrent.CompletableFuture;

            public class Two {
                public async CompletableFuture<String> run(CompletableFuture<String> f) {
                    return await f;
                }
            }
            """;

    @Test
    void sourceMapOptionWritesSidecarNextToGeneratedFile() throws IOException {
        Path file = write("src/Two.jasync", ASYNC_SOURCE);
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), "--source-map", file.toString()), stderr());

        String map = Files.readString(outDir.resolve("app/Two.java.jasyncmap"), StandardCharsets.UTF_8);
        assertTrue(map.startsWith("{\"version\":1,\"source\":\"Two.jasync\",\"generated\":\"Two.java\",\"lines\":["), map);
        String java = Files.readString(outDir.resolve("app/Two.java"), StandardCharsets.UTF_8);
        assertTrue(java.contains("\n// @javaasync-generated source=Two.jasync\n"), java);
    }

    @Test
    void defaultOutputHasNoSidecar() throws IOException {
        Path file = write("src/Two.jasync", ASYNC_SOURCE);
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_OK, run("-d", outDir.toString(), file.toString()), stderr());

        assertTrue(Files.exists(outDir.resolve("app/Two.java")));
        assertFalse(Files.exists(outDir.resolve("app/Two.java.jasyncmap")));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertEquals("", stderr());
    }

    @Test
    void jsonDiagnosticsAreWrittenToStandardOutput() throws IOException {
        Path bad = write("src/Bad.jasync", "class Bad {\n  async int \"x\";\n}\n");
        Path outDir = temp.resolve("out");

        assertEquals(Main.EXIT_COMPILE_ERRORS, run("-d", outDir.toString(), "--diagnostics=json", bad.toString()));

        String json = out.toString(StandardCharsets.UTF_8);
        assertTrue(json.startsWith("{\"diagnostics\":[{\"source\":"), json);
        assertTrue(json.contains("\"line\":2,\"column\":"), json);
        assertTrue(json.contains("\"severity\":\"error\",\"code\":\"JA"), json);
        assertEquals("", stderr());
        assertFalse(Files.exists(outDir));
    }

    @Test
    void jsonDiagnosticsAreEmptyWhenThereAreNone() throws IOException {
        Path file = write("src/Two.jasync", ASYNC_SOURCE);

        assertEquals(Main.EXIT_OK, run("-d", temp.resolve("out").toString(), "--diagnostics=json", file.toString()),
                stderr());

        assertEquals("{\"diagnostics\":[]}" + System.lineSeparator(), out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void outputCollisionsAreInTheJsonDiagnostics() throws IOException {
        Path one = write("one/demo/A.jasync", "package demo; class A { }\n");
        Path two = write("two/demo/A.jasync", "package demo; class A { }\n");

        assertEquals(Main.EXIT_COMPILE_ERRORS,
                run("-d", temp.resolve("out").toString(), "--diagnostics=json", one.toString(), two.toString()));

        String json = out.toString(StandardCharsets.UTF_8);
        assertTrue(json.contains("both generate"), json);
        assertEquals("", stderr());
    }

    @Test
    void unknownDiagnosticsFormatIsAUsageError() {
        assertEquals(Main.EXIT_USAGE, run("-d", "out", "--diagnostics=xml", "x.jasync"));
    }
}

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
        assertEquals(Main.EXIT_USAGE, run("-d", "out", temp.resolve("missing.jasync").toString()));
        assertEquals(Main.EXIT_USAGE, run("-d", "out", temp.toString()));
        assertTrue(stderr().contains("no .jasync files found"), stderr());
    }

    @Test
    void help() {
        assertEquals(Main.EXIT_OK, run("--help"));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("Usage: javaasync"));
    }
}

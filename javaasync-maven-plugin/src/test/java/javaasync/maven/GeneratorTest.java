package javaasync.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GeneratorTest {

    private static final String GREETER = """
            package demo;
            import java.util.concurrent.CompletableFuture;
            public class Greeter {
                public async CompletableFuture<String> greet(String name) {
                    String s = await CompletableFuture.completedFuture("Hello, " + name);
                    return s;
                }
            }
            """;

    @TempDir
    Path project;

    Path sources;
    Path output;
    Path state;

    @BeforeEach
    void layout() throws IOException {
        sources = Files.createDirectories(project.resolve("src/main/jasync"));
        output = project.resolve("target/generated-sources/javaasync");
        state = project.resolve("target/javaasync/generate.properties");
    }

    private Generator.Request request(List<Path> classPath, List<Path> sourcePath) {
        return new Generator.Request(project, sources, output, state, classPath, sourcePath,
                project.resolve("target/classes"), StandardCharsets.UTF_8, "1");
    }

    private Generator.Request request() {
        return request(List.of(), List.of());
    }

    private Path write(String relative, String text) throws IOException {
        Path file = sources.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return file;
    }

    @Test
    void generatesJavaAndBothMaps() throws IOException {
        write("demo/Greeter.jasync", GREETER);

        Generator.Outcome outcome = new Generator().run(request());

        assertTrue(outcome.regenerated());
        assertFalse(outcome.hasErrors(), outcome.diagnostics().toString());
        Path java = output.resolve("demo/Greeter.java");
        assertTrue(Files.readString(java).contains("@javaasync-generated source=Greeter.jasync"));
        assertTrue(Files.readString(output.resolve("demo/Greeter.java.jasyncmap")).contains("\"source\":\"Greeter.jasync\""));
        String smap = Files.readString(output.resolve("demo/Greeter.java.smap"));
        assertTrue(smap.startsWith("SMAP\nGreeter.java\nJavaAsync\n"), smap);
        assertTrue(smap.contains("\nsrc/main/jasync/demo/Greeter.jasync\n"), smap);
    }

    @Test
    void doesNothingWhenNothingChanged() throws IOException {
        write("demo/Greeter.jasync", GREETER);
        new Generator().run(request());
        Path java = output.resolve("demo/Greeter.java");
        FileTime before = Files.getLastModifiedTime(java);

        Generator.Outcome second = new Generator().run(request());

        assertFalse(second.regenerated());
        assertEquals(before, Files.getLastModifiedTime(java));
    }

    @Test
    void regeneratesWhenASourceChangesButLeavesIdenticalOutputsAlone() throws IOException {
        Path source = write("demo/Greeter.jasync", GREETER);
        write("demo/Other.jasync", "package demo;\nclass Other { }\n");
        new Generator().run(request());
        Path other = output.resolve("demo/Other.java");
        FileTime otherTime = Files.getLastModifiedTime(other);
        Files.setLastModifiedTime(other, FileTime.fromMillis(otherTime.toMillis() - 60_000));
        FileTime old = Files.getLastModifiedTime(other);

        Files.writeString(source, GREETER.replace("Hello, ", "Hi, "));
        Files.setLastModifiedTime(source, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Generator.Outcome outcome = new Generator().run(request());

        assertTrue(outcome.regenerated());
        assertTrue(Files.readString(output.resolve("demo/Greeter.java")).contains("Hi, "));
        assertEquals(old, Files.getLastModifiedTime(other), "an output with the same content is not rewritten");
    }

    @Test
    void regeneratesWhenTheClassPathChanges() throws IOException {
        write("demo/Greeter.jasync", GREETER);
        // Not in the temp directory: on Windows javac keeps the jar open until it is collected.
        Path jar = Files.createTempFile("javaasync-test", ".jar");
        jar.toFile().deleteOnExit();
        writeJar(jar, "one");
        new Generator().run(request(List.of(jar), List.of()));
        assertFalse(new Generator().run(request(List.of(jar), List.of())).regenerated());

        writeJar(jar, "two entries");
        assertTrue(new Generator().run(request(List.of(jar), List.of())).regenerated());
    }

    private static void writeJar(Path jar, String text) throws IOException {
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.zip.ZipEntry("note.txt"));
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    @Test
    void ownClassOutputDoesNotCountAsAChangeOfTheClassPath() throws IOException {
        write("demo/Greeter.jasync", GREETER);
        Path classes = Files.createDirectories(project.resolve("target/classes"));
        new Generator().run(request(List.of(classes), List.of()));

        Files.writeString(classes.resolve("A.class"), "compiled");

        assertFalse(new Generator().run(request(List.of(classes), List.of())).regenerated());
    }

    @Test
    void regeneratesWhenAJavaSourceOfTheSourcePathChanges() throws IOException {
        write("demo/Greeter.jasync", GREETER);
        Path javaRoot = Files.createDirectories(project.resolve("src/main/java/demo"));
        Path helper = Files.writeString(javaRoot.resolve("Helper.java"), "package demo; class Helper { }");
        Path root = project.resolve("src/main/java");
        new Generator().run(request(List.of(), List.of(root)));
        assertFalse(new Generator().run(request(List.of(), List.of(root))).regenerated());

        Files.writeString(helper, "package demo; class Helper { int x; }");
        assertTrue(new Generator().run(request(List.of(), List.of(root))).regenerated());
    }

    @Test
    void usesJavaTypesOfTheSameModuleFromTheSourcePath() throws IOException {
        Path javaRoot = Files.createDirectories(project.resolve("src/main/java/demo"));
        Files.writeString(javaRoot.resolve("Helper.java"),
                "package demo;\npublic class Helper { public static String name() { return \"x\"; } }\n");
        write("demo/Greeter.jasync", GREETER.replace("\"Hello, \" + name", "\"Hello, \" + Helper.name()"));

        Generator.Outcome withoutPath = new Generator().run(request());
        assertTrue(withoutPath.hasErrors());
        assertFalse(Files.exists(output.resolve("demo/Greeter.java")), "nothing is written for a source with errors");

        Generator.Outcome withPath = new Generator().run(request(List.of(), List.of(project.resolve("src/main/java"))));
        assertFalse(withPath.hasErrors(), withPath.diagnostics().toString());
        assertTrue(Files.exists(output.resolve("demo/Greeter.java")));
    }

    @Test
    void removesTheOutputsOfDeletedSources() throws IOException {
        Path gone = write("demo/sub/Gone.jasync", "package demo.sub;\nclass Gone { }\n");
        write("demo/Greeter.jasync", GREETER);
        new Generator().run(request());
        assertTrue(Files.exists(output.resolve("demo/sub/Gone.java.smap")));

        Files.delete(gone);
        Generator.Outcome outcome = new Generator().run(request());

        assertTrue(outcome.regenerated());
        assertFalse(Files.exists(output.resolve("demo/sub")), "file and empty directory are gone");
        assertTrue(Files.exists(output.resolve("demo/Greeter.java")));
    }

    @Test
    void errorsAreReportedAndKeepTheEarlierOutputs() throws IOException {
        Path source = write("demo/Greeter.jasync", GREETER);
        new Generator().run(request());

        Files.writeString(source, GREETER.replace("return s;", "return s")); // missing semicolon
        Files.setLastModifiedTime(source, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Generator.Outcome outcome = new Generator().run(request());

        assertTrue(outcome.hasErrors());
        assertEquals(source.toString(), outcome.diagnostics().get(0).source());
        assertTrue(Files.exists(output.resolve("demo/Greeter.java")));
        assertTrue(new Generator().run(request()).hasErrors(), "the failed run is repeated, not remembered as done");
    }

    @Test
    void twoSourcesForTheSameOutputAreAnError() throws IOException {
        write("a/Same.jasync", "package demo;\nclass Same { }\n");
        write("b/Same.jasync", "package demo;\nclass Same { }\n");

        Generator.Outcome outcome = new Generator().run(request());

        assertTrue(outcome.hasErrors());
        assertTrue(outcome.diagnostics().stream().anyMatch(d -> d.message().contains("both generate")));
    }

    @Test
    void noSourcesAndNoDirectoryIsFine() throws IOException {
        Files.delete(sources);
        Generator.Outcome outcome = new Generator().run(request());
        assertFalse(outcome.hasErrors());
        assertEquals(List.of(), outcome.sources());
    }

    @Test
    void sourcePathInTheSmapIsRelativeToTheProject() {
        assertEquals("src/main/jasync/demo/A.jasync",
                Generator.projectPath(project, project.resolve("src/main/jasync/demo/A.jasync")));
    }
}

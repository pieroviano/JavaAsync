package javaasync.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javaasync.lsp.Protocol.ConfigureParams;
import javaasync.lsp.Protocol.LineParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerTest {

    static final String GOOD = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Hello {
                public async CompletableFuture<String> greet(String name) {
                    String s = await CompletableFuture.completedFuture("Hello, " + name);
                    return s;
                }
            }
            """;

    static final String BROKEN_SYNTAX = GOOD.replace("return s;", "return s");

    static final String TYPE_ERROR = GOOD.replace("return s;", "return 42;");

    @TempDir
    Path dir;

    ServerHarness h;
    String uri;

    @BeforeEach
    void start() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        h = new ServerHarness(dir, 300);
        h.initialize();
        uri = h.write("src/main/jasync/demo/Hello.jasync", GOOD);
    }

    @AfterEach
    void stop() throws Exception {
        h.close();
    }

    private Path generatedJava() {
        return dir.resolve("target/generated-sources/javaasync/demo/Hello.java");
    }

    private List<Diagnostic> diagnostics() {
        return h.client.latest.get(uri);
    }

    @Test
    void initializeAdvertisesFullSyncWithSave() throws Exception {
        org.eclipse.lsp4j.InitializeResult result = new ServerHarness(dir, 300).initialize();
        var sync = result.getCapabilities().getTextDocumentSync().getRight();
        assertEquals(TextDocumentSyncKind.Full, sync.getChange());
        assertTrue(sync.getOpenClose());
        assertNotNull(sync.getSave());
        assertEquals("JavaAsync Language Server", result.getServerInfo().getName());
    }

    @Test
    void cleanDocumentHasNoDiagnostics() throws Exception {
        h.open(uri, GOOD);
        h.await("first diagnostics", () -> diagnostics() != null);
        assertEquals(List.of(), diagnostics());
    }

    @Test
    void syntaxErrorIsPublishedWithCodeDescription() throws Exception {
        h.open(uri, BROKEN_SYNTAX);
        h.await("diagnostics", () -> diagnostics() != null && !diagnostics().isEmpty());
        Diagnostic d = diagnostics().get(0);
        assertEquals(DiagnosticSeverity.Error, d.getSeverity());
        assertEquals("JA0001", d.getCode().getLeft());
        assertEquals("javaasync", d.getSource());
        assertTrue(d.getCodeDescription().getHref().endsWith("language-spec.md#diagnostic-codes"));
        // "return s" is on line 8 (0-based 7); the error is at the end of that line or the start of the next.
        assertTrue(d.getRange().getStart().getLine() >= 7 && d.getRange().getStart().getLine() <= 8, d.toString());
    }

    @Test
    void javacErrorsAreReported() throws Exception {
        h.open(uri, TYPE_ERROR);
        h.await("diagnostics", () -> diagnostics() != null && !diagnostics().isEmpty());
        Diagnostic d = diagnostics().get(0);
        assertEquals("JA0002", d.getCode().getLeft());
        assertEquals(7, d.getRange().getStart().getLine());
    }

    @Test
    void changesAreDebounced() throws Exception {
        h.open(uri, GOOD);
        h.await("first diagnostics", () -> diagnostics() != null);
        long before = h.client.count(uri);
        for (int i = 0; i < 10; i++) {
            h.change(uri, i % 2 == 0 ? BROKEN_SYNTAX : GOOD);
        }
        h.change(uri, TYPE_ERROR);
        Thread.sleep(100);
        assertEquals(before, h.client.count(uri), "nothing is published before the debounce has passed");
        h.await("diagnostics of the last text", () -> h.client.count(uri) > before);
        Thread.sleep(600);
        assertEquals(before + 1, h.client.count(uri), "one analysis for the whole burst");
        assertEquals("JA0002", diagnostics().get(0).getCode().getLeft());
    }

    @Test
    void fixingTheErrorClearsTheDiagnostics() throws Exception {
        h.open(uri, BROKEN_SYNTAX);
        h.await("errors", () -> diagnostics() != null && !diagnostics().isEmpty());
        h.change(uri, GOOD);
        h.await("no errors", () -> diagnostics().isEmpty());
    }

    @Test
    void closingTheDocumentClearsItsDiagnostics() throws Exception {
        h.open(uri, BROKEN_SYNTAX);
        h.await("errors", () -> diagnostics() != null && !diagnostics().isEmpty());
        h.remote.getTextDocumentService().didClose(new org.eclipse.lsp4j.DidCloseTextDocumentParams(
                new org.eclipse.lsp4j.TextDocumentIdentifier(uri)));
        h.await("cleared", () -> diagnostics().isEmpty());
    }

    @Test
    void changeInOneDocumentRefreshesTheOthers() throws Exception {
        String user = h.write("src/main/jasync/demo/User.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class User {
                    public async CompletableFuture<String> run() {
                        return await new Hello().greet("x");
                    }
                }
                """);
        h.open(uri, GOOD);
        h.open(user, Files.readString(Path.of(java.net.URI.create(user))));
        h.await("both analyzed", () -> h.client.latest.get(user) != null && diagnostics() != null);
        assertEquals(List.of(), h.client.latest.get(user));
        h.change(uri, GOOD.replace("greet", "greeting"));
        h.await("User now has an error", () -> !h.client.latest.get(user).isEmpty());
        assertEquals("JA0002", h.client.latest.get(user).get(0).getCode().getLeft());
    }

    @Test
    void saveGeneratesJavaMapAndSmapInTheGeneratedFolder() throws Exception {
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated file", () -> Files.exists(generatedJava()) && Files.exists(dir.resolve(
                "target/generated-sources/javaasync/demo/Hello.java.smap")));
        String java = Files.readString(generatedJava());
        assertTrue(java.contains("@javaasync-generated source=Hello.jasync"), java);
        assertFalse(java.contains("await "), "the generated code is plain Java: " + java);
        String smap = Files.readString(dir.resolve("target/generated-sources/javaasync/demo/Hello.java.smap"));
        assertTrue(smap.contains("src/main/jasync/demo/Hello.jasync"), smap);
        assertTrue(Files.readString(dir.resolve("target/generated-sources/javaasync/demo/Hello.java.jasyncmap"))
                .contains("\"source\":\"Hello.jasync\""));
    }

    @Test
    void savingTwiceDoesNotRewriteUnchangedFiles() throws Exception {
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated file", () -> Files.exists(generatedJava()));
        Thread.sleep(300);
        FileTime old = FileTime.from(1_000_000, TimeUnit.SECONDS);
        Files.setLastModifiedTime(generatedJava(), old);
        h.save(uri);
        h.server.await();
        assertEquals(old, Files.getLastModifiedTime(generatedJava()));
    }

    @Test
    void documentWithErrorsIsNotGeneratedAndKeepsTheLastGoodJava() throws Exception {
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated file", () -> Files.exists(generatedJava()));
        String good = Files.readString(generatedJava());
        h.change(uri, TYPE_ERROR);
        h.save(uri);
        h.await("error reported", () -> diagnostics() != null && !diagnostics().isEmpty());
        h.server.await();
        assertEquals(good, Files.readString(generatedJava()));
    }

    @Test
    void errorDocumentIsNeverGeneratedFromScratch() throws Exception {
        h.open(uri, TYPE_ERROR);
        h.save(uri);
        h.await("error reported", () -> diagnostics() != null && !diagnostics().isEmpty());
        h.server.await();
        assertFalse(Files.exists(generatedJava()));
    }

    @Test
    void generatorRestrictionsAreReportedOnSave() throws Exception {
        String restricted = """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Hello {
                    CompletableFuture<Boolean> b() { return CompletableFuture.completedFuture(true); }

                    public async CompletableFuture<Void> m() {
                        String s = "x";
                        class Local extends Object { String g() { return s; } }
                        await b();
                    }
                }
                """;
        h.open(uri, restricted);
        h.await("analysis", () -> diagnostics() != null);
        assertEquals(List.of(), diagnostics(), "the restrictions are known only after generating");
        h.save(uri);
        h.await("restriction", () -> !diagnostics().isEmpty());
        assertEquals("JA9004", diagnostics().get(0).getCode().getLeft());
        assertEquals(9, diagnostics().get(0).getRange().getStart().getLine());
        assertFalse(Files.exists(generatedJava()));
        h.change(uri, GOOD);
        h.await("cleared by the edit", () -> diagnostics().isEmpty());
    }

    @Test
    void generateAllWritesClosedDocumentsAndRemovesOrphans() throws Exception {
        h.write("src/main/jasync/demo/Other.jasync", GOOD.replace("Hello", "Other"));
        Path orphan = dir.resolve("target/generated-sources/javaasync/demo/Gone.java");
        Files.createDirectories(orphan.getParent());
        Files.writeString(orphan, "// Generated by JavaAsync\n// @javaasync-generated source=Gone.jasync\nclass Gone {}\n");
        Path handWritten = dir.resolve("target/generated-sources/javaasync/demo/Mine.java");
        Files.writeString(handWritten, "class Mine {}\n");

        Protocol.GenerateAllResult result = h.remote.generateAll().get(60, TimeUnit.SECONDS);
        assertEquals(2, result.generated());
        assertEquals(0, result.failed());
        assertTrue(Files.exists(generatedJava()));
        assertTrue(Files.exists(dir.resolve("target/generated-sources/javaasync/demo/Other.java")));
        assertFalse(Files.exists(orphan));
        assertTrue(Files.exists(handWritten), "files without the marker are not ours");
    }

    private static final String RESTRICTED = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Hello {
                CompletableFuture<Boolean> b() { return CompletableFuture.completedFuture(true); }

                public async CompletableFuture<Void> m() {
                    String s = "x";
                    class Local extends Object { String g() { return s; } }
                    await b();
                }
            }
            """;

    @Test
    void generateAllKeepsRestrictionsForClientUrisWithEncodedDriveLetter() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        String normal = h.write("src/main/jasync/demo/Hello.jasync", RESTRICTED);
        String raw = "file:///" + Character.toLowerCase(normal.charAt(8)) + "%3A" + normal.substring(10);
        h.open(raw, RESTRICTED);
        h.await("analysis", () -> h.client.latest.get(raw) != null);
        h.remote.generateAll().get(60, TimeUnit.SECONDS);
        h.await("restriction", () -> h.client.latest.get(raw).stream().anyMatch(d -> "JA9004".equals(d.getCode().getLeft())));
        h.change(raw, GOOD);
        h.await("cleared by the edit", () -> h.client.latest.get(raw).isEmpty());
    }

    @Test
    void generateAllWritesANestedModuleOnceIntoItsOwnProject(@TempDir Path ws) throws Exception {
        Path app = ws.resolve("app");
        Files.createDirectories(app);
        Files.writeString(app.resolve("pom.xml"), "<project/>");
        try (ServerHarness n = new ServerHarness(ws, 300)) {
            n.initialize();
            n.write("app/src/main/jasync/demo/Hello.jasync", GOOD);
            n.remote.configure(new ConfigureParams(List.of(new ProjectConfig(app.toUri().toString()))));
            Protocol.GenerateAllResult result = n.remote.generateAll().get(60, TimeUnit.SECONDS);
            assertEquals(1, result.generated());
            assertTrue(Files.exists(app.resolve("target/generated-sources/javaasync/demo/Hello.java")));
        }
    }

    @Test
    void javaChangesRefreshOpenDocuments() throws Exception {
        h.open(uri, GOOD);
        h.await("analysis", () -> diagnostics() != null);
        long before = h.client.count(uri);
        h.remote.getWorkspaceService().didChangeWatchedFiles(new DidChangeWatchedFilesParams(
                List.of(new FileEvent(dir.resolve("src/main/java/demo/Names.java").toUri().toString(), FileChangeType.Changed))));
        h.await("republished", () -> h.client.count(uri) > before);
    }

    @Test
    void generateAllReportsDocumentsWithErrors() throws Exception {
        String broken = h.write("src/main/jasync/demo/Broken.jasync", BROKEN_SYNTAX.replace("Hello", "Broken"));
        Protocol.GenerateAllResult result = h.remote.generateAll().get(60, TimeUnit.SECONDS);
        assertEquals(1, result.generated());
        assertEquals(1, result.failed());
        assertTrue(result.failedUris().get(0).endsWith("Broken.jasync"), result.failedUris().toString());
        assertNotNull(broken);
    }

    @Test
    void testSourcesGoToTheTestGeneratedFolder() throws Exception {
        String test = h.write("src/test/jasync/demo/HelloTest.jasync", GOOD.replace("Hello", "HelloTest"));
        h.open(test, Files.readString(Path.of(java.net.URI.create(test))));
        h.save(test);
        h.await("generated test file", () -> Files.exists(
                dir.resolve("target/generated-test-sources/javaasync/demo/HelloTest.java")));
    }

    @Test
    void locationsMapBetweenSourceAndGeneratedLines() throws Exception {
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated file", () -> Files.exists(generatedJava()));
        h.server.await();
        // "return s;" is line 8 (0-based 7) of the source.
        Protocol.LineLocation gen = h.remote.generatedLocation(new LineParams(uri, 7)).get(30, TimeUnit.SECONDS);
        assertNotNull(gen);
        assertTrue(gen.uri().endsWith("target/generated-sources/javaasync/demo/Hello.java"), gen.uri());
        List<String> lines = Files.readAllLines(generatedJava());
        assertTrue(lines.get(gen.line()).contains("s"), lines.get(gen.line()));

        Protocol.LineLocation back = h.remote.sourceLocation(new LineParams(gen.uri(), gen.line()))
                .get(30, TimeUnit.SECONDS);
        assertNotNull(back);
        assertTrue(back.uri().endsWith("Hello.jasync"), back.uri());
        assertEquals(7, back.line());
    }

    @Test
    void generatedLocationGeneratesAMissingFile() throws Exception {
        h.open(uri, GOOD);
        Protocol.LineLocation gen = h.remote.generatedLocation(new LineParams(uri, 7)).get(60, TimeUnit.SECONDS);
        assertNotNull(gen);
        assertTrue(Files.exists(generatedJava()));
    }

    @Test
    void generatedLocationOfADocumentWithErrorsIsNull() throws Exception {
        h.open(uri, TYPE_ERROR);
        assertNull(h.remote.generatedLocation(new LineParams(uri, 7)).get(60, TimeUnit.SECONDS));
        assertFalse(Files.exists(generatedJava()));
    }

    @Test
    void sourceLocationWorksForFilesFromAnEarlierSession() throws Exception {
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated file", () -> Files.exists(generatedJava()));
        h.server.await();
        // A second server never generated it, as after a restart or a Maven build.
        try (ServerHarness second = new ServerHarness(dir, 300)) {
            second.initialize();
            Protocol.LineLocation back = second.remote.sourceLocation(
                    new LineParams(generatedJava().toUri().toString(), 9)).get(30, TimeUnit.SECONDS);
            assertNotNull(back);
            assertTrue(back.uri().endsWith("Hello.jasync"), back.uri());
        }
    }

    @Test
    void locationOfAnUnknownFileIsNull() throws Exception {
        assertNull(h.remote.generatedLocation(new LineParams(dir.resolve("src/main/jasync/Nope.jasync").toUri().toString(), 0))
                .get(30, TimeUnit.SECONDS));
    }

    @Test
    void deletingTheSourceDeletesItsGeneratedFiles() throws Exception {
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated file", () -> Files.exists(generatedJava()));
        h.remote.getTextDocumentService().didClose(new org.eclipse.lsp4j.DidCloseTextDocumentParams(
                new org.eclipse.lsp4j.TextDocumentIdentifier(uri)));
        Files.delete(Path.of(java.net.URI.create(uri)));
        h.remote.getWorkspaceService().didChangeWatchedFiles(
                new DidChangeWatchedFilesParams(List.of(new FileEvent(uri, FileChangeType.Deleted))));
        h.await("generated file removed", () -> !Files.exists(generatedJava()));
        assertFalse(Files.exists(dir.resolve("target/generated-sources/javaasync/demo/Hello.java.smap")));
    }

    @Test
    void configureSetsClassPathAndGeneratedFolder() throws Exception {
        Path gen = dir.resolve("custom-gen");
        h.remote.configure(new ConfigureParams(List.of(new ProjectConfig(dir.toUri().toString(), List.of(),
                null, null, gen.toString(), null))));
        h.open(uri, GOOD);
        h.save(uri);
        h.await("generated in the configured folder", () -> Files.exists(gen.resolve("demo/Hello.java")));
        assertFalse(Files.exists(generatedJava()));
    }

    @Test
    void classPathFromConfigureIsUsedForAnalysis() throws Exception {
        Path classes = dir.resolve("lib-classes");
        Path src = dir.resolve("lib-src/lib/Util.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, "package lib; public class Util { public static String hi() { return \"hi\"; } }");
        Files.createDirectories(classes);
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, null, null, "-d", classes.toString(), src.toString()));

        String text = """
                package demo;

                import java.util.concurrent.CompletableFuture;
                import lib.Util;

                public class Uses {
                    public async CompletableFuture<String> m() {
                        return await CompletableFuture.completedFuture(Util.hi());
                    }
                }
                """;
        String usesUri = h.write("src/main/jasync/demo/Uses.jasync", text);
        h.open(usesUri, text);
        h.await("error without the class path", () -> h.client.latest.get(usesUri) != null
                && !h.client.latest.get(usesUri).isEmpty());

        h.remote.configure(new ConfigureParams(List.of(new ProjectConfig(dir.toUri().toString(),
                List.of(classes.toString()), null, null, null, null))));
        h.await("clean with the class path", () -> h.client.latest.get(usesUri).isEmpty());
    }
}

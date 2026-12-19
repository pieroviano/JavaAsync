package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import javaasync.compiler.DiagnosticCode;
import javax.lang.model.element.ElementKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceTest {

    private static final String URI = "file:///proj/src/demo/Hello.jasync";

    private final Workspace workspace = new Workspace();

    @TempDir
    Path temp;

    @AfterEach
    void close() {
        workspace.close();
    }

    /** The text without the {@code |} marker, and the offset of the marker. */
    private record Marked(String text, int offset) {
        static Marked of(String marked) {
            int offset = marked.indexOf('|');
            assertTrue(offset >= 0, "no marker");
            return new Marked(marked.substring(0, offset) + marked.substring(offset + 1), offset);
        }
    }

    private Analysis analyze(String text) {
        workspace.setDocument(URI, text);
        return workspace.analyze(URI);
    }

    private static String slice(Analysis a, Range r) {
        return a.text().substring(r.start(), r.end());
    }

    private static final String HELLO = """
            package demo;

            import java.util.ArrayList;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;

            public class Hello {
                private int counter;

                public async CompletableFuture<String> greet(String name) {
                    String value = await load(name);
                    List<String> list = new ArrayList<>();
                    list.add(value);
                    return value.toUpperCase() + list.size() + counter;
                }

                CompletableFuture<String> load(String s) {
                    return CompletableFuture.completedFuture(s);
                }
            }
            """;

    // ---------------------------------------------------------------------------------------------------------
    // Problems

    @Test
    void cleanDocumentHasNoProblems() {
        Analysis a = analyze(HELLO);
        assertEquals(List.of(), a.problems());
        assertFalse(a.hasErrors());
        assertTrue(a.failure().isEmpty());
    }

    @Test
    void javacErrorsInAsyncMethodsAreReportedAtTheirSourcePosition() {
        String text = HELLO.replace("value.toUpperCase()", "value.toUpperCas()");
        Analysis a = analyze(text);
        assertEquals(1, a.problems().size(), a.problems().toString());
        Problem p = a.problems().get(0);
        assertEquals(DiagnosticCode.JAVA, p.diagnostic().code());
        assertTrue(p.diagnostic().message().contains("cannot find symbol"), p.diagnostic().message());
        assertEquals(14, p.diagnostic().line());
        assertEquals("value.toUpperCas", slice(a, p.range()));
    }

    @Test
    void awaitOfSomethingThatIsNotAFutureIsAnError() {
        Analysis a = analyze(HELLO.replace("await load(name)", "await name"));
        assertEquals(1, a.problems().size(), a.problems().toString());
        assertEquals(11, a.problems().get(0).diagnostic().line());
        assertTrue(slice(a, a.problems().get(0).range()).contains("name"), a.problems().toString());
    }

    @Test
    void asyncRuleViolationsAreProblems() {
        Analysis a = analyze(HELLO.replace("public async CompletableFuture<String> greet", "public async String greet"));
        assertEquals(1, a.problems().stream().filter(p -> p.diagnostic().code() == DiagnosticCode.ASYNC_INVALID_RETURN_TYPE)
                .count(), a.problems().toString());
        assertTrue(a.hasErrors());
    }

    @Test
    void syntaxErrorsComeFromTheParserOnly() {
        Analysis a = analyze(HELLO.replace("list.add(value);", "list.add(value;"));
        assertFalse(a.problems().isEmpty());
        assertTrue(a.problems().stream().allMatch(p -> p.diagnostic().code() == DiagnosticCode.SYNTAX),
                a.problems().toString());
        assertEquals(13, a.problems().get(0).diagnostic().line());
        assertTrue(a.failure().isEmpty());
    }

    @Test
    void methodsThatParsedAreAnalyzedAroundASyntaxError() {
        String text = """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Hello {
                    async CompletableFuture<String> broken() {
                        String s = await ;
                        return s;
                    }

                    async CompletableFuture<Integer> fine() {
                        int n = await CompletableFuture.completedFuture("not an int");
                        return n;
                    }

                    void plain() {
                        int x = "text";
                    }
                }
                """;
        Analysis a = analyze(text);
        assertTrue(a.problems().stream().anyMatch(p -> p.diagnostic().code() == DiagnosticCode.SYNTAX
                && p.diagnostic().line() == 7), a.problems().toString());
        List<Integer> javacLines = a.problems().stream().filter(p -> p.diagnostic().code() == DiagnosticCode.JAVA)
                .map(p -> p.diagnostic().line()).toList();
        assertEquals(List.of(12, 17), javacLines, a.problems().toString());
        assertTrue(a.failure().isEmpty());
    }

    @Test
    void codeAfterAnIncompleteMethodIsStillAnalyzed() {
        Analysis a = analyze("""
                class A {
                    async java.util.concurrent.CompletableFuture<String> m() {
                        return await
                    }
                    int f() {
                        return "x";
                    }
                }
                """);
        assertTrue(a.problems().stream().anyMatch(p -> p.diagnostic().code() == DiagnosticCode.SYNTAX));
        assertTrue(a.problems().stream().anyMatch(p -> p.diagnostic().code() == DiagnosticCode.JAVA
                && p.diagnostic().line() == 6), a.problems().toString());
    }

    @Test
    void problemsAreOrderedByPosition() {
        Analysis a = analyze("class A {\n  int a = \"x\";\n  int b = \"y\";\n}\n");
        List<Integer> starts = a.problems().stream().map(p -> p.range().start()).toList();
        assertEquals(2, starts.size());
        assertTrue(starts.get(0) < starts.get(1));
    }

    @Test
    void emptyDocumentIsFine() {
        assertEquals(List.of(), analyze("").problems());
    }

    // ---------------------------------------------------------------------------------------------------------
    // Positions

    @Test
    void elementAtVariableReferenceAndDeclaration() {
        Marked m = Marked.of(HELLO.replace("list.add(value);", "list.add(va|lue);"));
        Analysis a = analyze(m.text());
        ElementInfo e = a.elementAt(m.offset()).orElseThrow();
        assertEquals("value", e.name());
        assertEquals(ElementKind.LOCAL_VARIABLE, e.kind());
        assertEquals(Optional.of("java.lang.String"), e.type());
        assertEquals("value", slice(a, e.range()));
        Location declaration = e.declaration().orElseThrow();
        assertEquals(a.uri(), declaration.uri());
        assertEquals("value", slice(a, declaration.range()));
        assertEquals(m.text().indexOf("String value") + "String ".length(), declaration.range().start());
    }

    @Test
    void elementAtDeclarationName() {
        Marked m = Marked.of(HELLO.replace("String value", "String va|lue"));
        Analysis a = analyze(m.text());
        ElementInfo e = a.elementAt(m.offset()).orElseThrow();
        assertEquals("value", e.name());
        assertEquals(e.range(), e.declaration().orElseThrow().range());
    }

    @Test
    void elementAtMethodCallsAndMembers() {
        Marked call = Marked.of(HELLO.replace("await load(name)", "await lo|ad(name)"));
        ElementInfo load = analyze(call.text()).elementAt(call.offset()).orElseThrow();
        assertEquals(ElementKind.METHOD, load.kind());
        assertEquals("java.util.concurrent.CompletableFuture<java.lang.String> load(java.lang.String s)",
                load.description());
        assertEquals("load", call.text().substring(load.declaration().orElseThrow().range().start(),
                load.declaration().orElseThrow().range().end()));

        Marked member = Marked.of(HELLO.replace("value.toUpperCase()", "value.toUpper|Case()"));
        ElementInfo upper = analyze(member.text()).elementAt(member.offset()).orElseThrow();
        assertEquals("toUpperCase", upper.name());
        assertEquals(ElementKind.METHOD, upper.kind());
        assertTrue(upper.declaration().isEmpty()); // in the JDK

        Marked field = Marked.of(HELLO.replace("+ counter;", "+ coun|ter;"));
        ElementInfo counter = analyze(field.text()).elementAt(field.offset()).orElseThrow();
        assertEquals(ElementKind.FIELD, counter.kind());
        assertEquals(Optional.of("int"), counter.type());
    }

    @Test
    void elementAtTypeNamesAndNothing() {
        Marked type = Marked.of(HELLO.replace("List<String> list", "Li|st<String> list"));
        ElementInfo list = analyze(type.text()).elementAt(type.offset()).orElseThrow();
        assertEquals(ElementKind.INTERFACE, list.kind());
        assertEquals("interface java.util.List", list.description());

        Marked nothing = Marked.of(HELLO.replace("return value", "return| value"));
        assertTrue(analyze(nothing.text()).elementAt(nothing.offset()).isEmpty());
    }

    @Test
    void awaitKeywordIsNotAnElementOfTheHelper() {
        Marked m = Marked.of(HELLO.replace("await load(name)", "aw|ait load(name)"));
        Analysis a = analyze(m.text());
        assertTrue(a.elementAt(m.offset()).isEmpty());
    }

    @Test
    void typeAtExpressionsAndAwait() {
        Marked await = Marked.of(HELLO.replace("await load(name)", "aw|ait load(name)"));
        Analysis a = analyze(await.text());
        TypeInfo awaited = a.typeAt(await.offset()).orElseThrow();
        assertEquals("java.lang.String", awaited.type());
        assertEquals("await load(name)", slice(a, awaited.range()));

        Marked call = Marked.of(HELLO.replace("list.add(value);", "list.si|ze();"));
        Analysis b = analyze(call.text());
        assertEquals("int", b.typeAt(call.offset()).orElseThrow().type());

        Marked variable = Marked.of(HELLO.replace("list.add(value);", "list.add(val|ue);"));
        assertEquals("java.lang.String", analyze(variable.text()).typeAt(variable.offset()).orElseThrow().type());
    }

    @Test
    void typeAtGenerics() {
        Marked m = Marked.of(HELLO.replace("list.add(value);", "li|st.add(value);"));
        assertEquals("java.util.List<java.lang.String>", analyze(m.text()).typeAt(m.offset()).orElseThrow().type());
    }

    @Test
    void scopeAtListsLocalsAndMembers() {
        Marked m = Marked.of(HELLO.replace("list.add(value);", "|list.add(value);"));
        Analysis a = analyze(m.text());
        ScopeInfo scope = a.scopeAt(m.offset()).orElseThrow();
        assertEquals(Optional.of("demo.Hello"), scope.enclosingClass());
        assertEquals(Optional.of("greet"), scope.enclosingMethod());
        List<String> names = scope.variables().stream().map(ScopeInfo.Variable::name).toList();
        assertTrue(names.containsAll(List.of("name", "value", "list")), names.toString());
        assertTrue(names.stream().noneMatch(n -> n.contains("javaasync")), names.toString());
        List<String> members = scope.members().stream().map(ScopeInfo.Member::name).toList();
        assertTrue(members.containsAll(List.of("counter", "load", "greet", "toString")), members.toString());
        assertEquals("java.lang.String", scope.variables().stream().filter(v -> v.name().equals("value"))
                .findFirst().orElseThrow().type());
    }

    @Test
    void scopeAtDoesNotListLocalsDeclaredLater() {
        Marked m = Marked.of(HELLO.replace("String value = await", "|String value = await"));
        ScopeInfo scope = analyze(m.text()).scopeAt(m.offset()).orElseThrow();
        List<String> names = scope.variables().stream().map(ScopeInfo.Variable::name).toList();
        assertTrue(names.contains("name"), names.toString());
        assertFalse(names.contains("value"), names.toString());
        assertFalse(names.contains("list"), names.toString());
    }

    @Test
    void positionsOutsideTheBrokenMethodStillAnswer() {
        Marked m = Marked.of(HELLO.replace("List<String> list = new ArrayList<>();\n        list.add(value);\n", "int x = ;\n")
                .replace("CompletableFuture<String> load(String |s", "CompletableFuture<String> load(String s")
                .replace("return CompletableFuture.completedFuture(s)", "return CompletableFuture.completedFuture(|s)"));
        Analysis a = analyze(m.text());
        assertTrue(a.hasErrors());
        assertTrue(a.failure().isEmpty());
        ElementInfo e = a.elementAt(m.offset()).orElseThrow();
        assertEquals("s", e.name());
        assertEquals("java.lang.String", a.typeAt(m.offset()).orElseThrow().type());
        a.elementAt(-5);
        a.elementAt(10_000_000);
        a.scopeAt(0);
    }

    @Test
    void positionsInsideAStubbedAsyncBodyAnswerNothing() {
        Marked m = Marked.of(HELLO.replace("List<String> list = new ArrayList<>();", "List<String> |list = new ArrayList<>(")
                .replace("String value = await load(name);", "String value = await load(name)"));
        Analysis a = analyze(m.text());
        assertTrue(a.hasErrors());
        for (int i = m.text().indexOf("{", m.text().indexOf("greet")); i <= m.text().lastIndexOf('}', m.text().indexOf("CompletableFuture<String> load")); i++) {
            int at = i;
            assertTrue(a.elementAt(at).isEmpty(), "element at " + at);
            assertTrue(a.typeAt(at).isEmpty(), "type at " + at);
            assertTrue(a.scopeAt(at).isEmpty(), "scope at " + at);
        }
    }

    @Test
    void driveLetterCaseDoesNotMatterInUris() {
        assertEquals(Workspace.normalize("file:///C:/x/A.jasync"), Workspace.normalize("file:///c%3A/x/A.jasync"));
    }

    @Test
    void openDocumentAndFileOnDiskAreOneDocument() throws IOException {
        Path root = temp.resolve("src");
        Path file = root.resolve("demo/A.jasync");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package demo; class A { }\n");
        String uri = file.toUri().toString();
        String odd = uri.replaceFirst("file:///([A-Za-z]):", "file:///" + "$1".toLowerCase() + "%3A");
        workspace.setSourcePath(List.of(root));
        workspace.setDocument(uri.matches("file:///[A-Za-z]:.*")
                ? "file:///" + Character.toLowerCase(uri.charAt(8)) + "%3A" + uri.substring(10) : odd,
                "package demo; class A { }\n");
        assertEquals(1, workspace.documents().size(), workspace.documents().toString());
        assertTrue(workspace.analyze(uri).problems().isEmpty());
    }

    @Test
    void unreadableJarOnTheClassPathIsSkipped() throws IOException {
        Path bogus = temp.resolve("bogus.jar");
        Files.writeString(bogus, "not a jar");
        workspace.setClassPath(List.of(bogus));
        Analysis a = analyze("class A { }\n");
        assertTrue(a.failure().isEmpty(), a.failure().toString());
        assertTrue(a.problems().isEmpty());
        assertTrue(workspace.generate(URI).diagnostics().isEmpty());
    }

    @Test
    void offsetsOutsideTheTextAreHandled() {
        Analysis a = analyze(HELLO);
        assertTrue(a.elementAt(-1).isEmpty());
        assertTrue(a.elementAt(HELLO.length() + 100).isEmpty());
        assertTrue(a.typeAt(HELLO.length() + 100).isEmpty());
    }

    // ---------------------------------------------------------------------------------------------------------
    // Several documents


    private static final String OTHER = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Other {
                public async CompletableFuture<Integer> compute() {
                    return 42;
                }
            }
            """;

    private static final String CALLER = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Caller {
                public async CompletableFuture<String> call() {
                    int n = await new Other().compute();
                    return "n=" + n;
                }
            }
            """;

    @Test
    void documentsRefereToEachOther() {
        workspace.setDocument("file:///proj/src/demo/Other.jasync", OTHER);
        workspace.setDocument("file:///proj/src/demo/Caller.jasync", CALLER);
        Analysis a = workspace.analyze("file:///proj/src/demo/Caller.jasync");
        assertEquals(List.of(), a.problems());
        int offset = CALLER.indexOf("compute") + 2;
        ElementInfo e = a.elementAt(offset).orElseThrow();
        assertEquals("compute", e.name());
        Location declaration = e.declaration().orElseThrow();
        assertTrue(declaration.uri().endsWith("/demo/Other.jasync"), declaration.uri());
        assertEquals("compute", OTHER.substring(declaration.range().start(), declaration.range().end()));
        assertEquals("java.lang.Integer", a.typeAt(CALLER.indexOf("await") + 2).orElseThrow().type());
    }

    @Test
    void changingADocumentChangesTheOthersAnalysis() {
        workspace.setDocument("file:///proj/src/demo/Other.jasync", OTHER);
        workspace.setDocument("file:///proj/src/demo/Caller.jasync", CALLER);
        assertEquals(List.of(), workspace.analyze("file:///proj/src/demo/Caller.jasync").problems());

        workspace.setDocument("file:///proj/src/demo/Other.jasync", OTHER.replace("compute", "calculate"));
        Analysis a = workspace.analyze("file:///proj/src/demo/Caller.jasync");
        assertEquals(1, a.problems().size(), a.problems().toString());
        assertEquals(7, a.problems().get(0).diagnostic().line());
    }

    @Test
    void documentsOnDiskAreFoundInSourceRootsAndOpenDocumentsWin() throws IOException {
        Path root = temp.resolve("src");
        Files.createDirectories(root.resolve("demo"));
        Path other = root.resolve("demo/Other.jasync");
        Files.writeString(other, OTHER);
        workspace.setSourcePath(List.of(root));
        String callerUri = root.resolve("demo/Caller.jasync").toUri().toString();
        workspace.setDocument(callerUri, CALLER);

        assertEquals(List.of(), workspace.analyze(callerUri).problems());
        assertTrue(workspace.documents().contains(other.toUri().toString()));

        // The editor has unsaved changes to Other.jasync.
        workspace.setDocument(other.toUri().toString(), OTHER.replace("compute", "calculate"));
        assertEquals(1, workspace.analyze(callerUri).problems().size());

        workspace.closeDocument(other.toUri().toString());
        assertEquals(List.of(), workspace.analyze(callerUri).problems());

        Files.writeString(other, OTHER.replace("compute", "other"));
        // The file's modification time may not change within the clock's resolution: change its size, too.
        Files.writeString(other, OTHER.replace("compute", "somethingElse"));
        assertEquals(1, workspace.analyze(callerUri).problems().size());
    }

    @Test
    void fileUrisAreNormalized() {
        workspace.setDocument("file:///c%3A/proj/A.jasync", "class A { }\n");
        assertEquals(workspace.documents(), List.of(Workspace.normalize("file:///c:/proj/A.jasync")));
        assertNotNull(workspace.analyze("file:///c:/proj/A.jasync"));
    }

    @Test
    void unknownDocumentIsAnArgumentError() {
        assertThrows(IllegalArgumentException.class, () -> workspace.analyze("file:///nope/A.jasync"));
        assertThrows(IllegalArgumentException.class, () -> workspace.generate("file:///nope/A.jasync"));
    }

    @Test
    void classPathIsUsedToResolveTypes() {
        String text = """
                class A {
                    int m() {
                        return javaasync.compiler.cli.Main.EXIT_OK;
                    }
                }
                """;
        workspace.setDocument(URI, text);
        assertEquals(1, workspace.analyze(URI).problems().size());

        workspace.setClassPath(List.of(Path.of("target", "classes").toAbsolutePath()));
        assertEquals(List.of(), workspace.analyze(URI).problems());

        workspace.setClassPath(List.of());
        assertEquals(1, workspace.analyze(URI).problems().size());
    }

    // ---------------------------------------------------------------------------------------------------------
    // Generation

    @Test
    void generateReturnsJavaAndSourceMap() {
        workspace.setDocument(URI, HELLO);
        Generated g = workspace.generate(URI);
        assertEquals(List.of(), g.diagnostics());
        assertEquals("demo/Hello.java", g.outputPath());
        String java = g.javaSource().orElseThrow();
        assertTrue(java.contains("\n// @javaasync-generated source=Hello.jasync\n"), java);
        assertFalse(java.contains("async CompletableFuture"));
        assertEquals("Hello.jasync", g.sourceMap().orElseThrow().sourceName());
        assertEquals(java.split("\n").length, g.sourceMap().orElseThrow().generatedLineCount());
    }

    @Test
    void generateReportsErrorsAndNoJava() {
        workspace.setDocument(URI, HELLO.replace("toUpperCase", "toUpperCas"));
        Generated g = workspace.generate(URI);
        assertTrue(g.hasErrors());
        assertTrue(g.javaSource().isEmpty());
        assertTrue(g.sourceMap().isEmpty());
    }

    @Test
    void generateIncludesTheRestrictionsOfTheTransformationThatAnalyzeDoesNot() {
        String text = """
                import java.util.concurrent.CompletableFuture;
                class A {
                    async CompletableFuture<String> m() {
                        Object o = new Object() { String s = "x"; };
                        String c = "x";
                        class Local extends Object { String g() { return c; } }
                        return await CompletableFuture.completedFuture("x");
                    }
                }
                """;
        workspace.setDocument(URI, text);
        assertEquals(List.of(), workspace.analyze(URI).problems());
        Generated g = workspace.generate(URI);
        assertTrue(g.hasErrors(), g.toString());
        assertEquals(DiagnosticCode.LOCAL_TYPE_IN_ASYNC, g.diagnostics().get(0).code());
    }

    @Test
    void generateIsNotBlockedByErrorsInUnrelatedDocuments() {
        workspace.setDocument("file:///proj/src/demo/Other.jasync", OTHER);
        workspace.setDocument("file:///proj/src/demo/Broken.jasync", "class Broken { int x = \"s\"; }\n");
        Generated g = workspace.generate("file:///proj/src/demo/Other.jasync");
        assertEquals(List.of(), g.diagnostics());
        assertTrue(g.javaSource().isPresent());
    }

    @Test
    void generateOfADocumentThatNeedsABrokenOneHasNoJava() {
        workspace.setDocument("file:///proj/src/demo/Other.jasync", OTHER.replace("return 42;", "return \"s\";"));
        workspace.setDocument("file:///proj/src/demo/Caller.jasync", CALLER);
        Generated g = workspace.generate("file:///proj/src/demo/Caller.jasync");
        assertTrue(g.javaSource().isEmpty());
    }

    @Test
    void generateOfSyntacticallyBrokenDocumentDoesNotThrow() {
        workspace.setDocument(URI, "class { async ");
        Generated g = workspace.generate(URI);
        assertTrue(g.hasErrors());
    }
}

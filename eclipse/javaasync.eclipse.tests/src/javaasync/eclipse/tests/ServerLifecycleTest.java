package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.ask;
import static javaasync.eclipse.tests.TestSupport.document;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.JavaAsyncConsole;
import javaasync.eclipse.ServerControl;
import org.eclipse.core.commands.Command;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.jface.text.IDocument;
import org.eclipse.lsp4e.LanguageServerWrapper;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.commands.ICommandService;
import org.eclipse.ui.handlers.IHandlerService;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/** One server for several projects, the commands, the console and the files that change under the server. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class ServerLifecycleTest {

    static IProject first;
    static IProject second;
    static IProject late;

    static final String SOURCE = """
            package %s;

            public class Counter {
                public async java.util.concurrent.CompletableFuture<Integer> count(int n) {
                    int doubled = await java.util.concurrent.CompletableFuture.completedFuture(n * 2);
                    return doubled + 1;
                }

                public async java.util.concurrent.CompletableFuture<Integer> twice(int n) {
                    return await count(n);
                }
            }
            """;

    @BeforeClass
    public static void createProjects() throws Exception {
        TestSupport.autoBuildOff();
        // Both exist before the server starts, so both are workspace folders of its initialize request.
        first = TestSupport.javaProject("lifecycle-one");
        second = TestSupport.javaProject("lifecycle-two");
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        for (IProject p : new IProject[] { first, second, late }) {
            if (p != null && p.exists()) {
                p.delete(true, true, null);
            }
        }
    }

    private static String uri(IDocument document) {
        return org.eclipse.lsp4e.LSPEclipseUtils.toUri(document).toString();
    }

    /** Opens the file and waits for the server; the first request starts it. */
    private static IDocument openAndConnect(IFile file) throws Exception {
        IEditorPart editor = TestSupport.open(file);
        IDocument document = document(editor);
        assertNotNull(ask(document, (w, s) -> CompletableFuture.completedFuture(s)));
        return document;
    }

    private static void assertHighlights(IDocument document, String text, String variable) throws Exception {
        int offset = text.indexOf(variable + " =");
        List<? extends DocumentHighlight> highlights = ask(document, (w, s) -> s.getTextDocumentService()
                .documentHighlight(new DocumentHighlightParams(new TextDocumentIdentifier(uri(document)),
                        TestSupport.position(text, offset + 1))));
        assertNotNull(highlights);
        assertEquals(variable, 2, highlights.size());
    }

    @Test
    public void a1_twoJavaProjectsShareOneServerAndEachIsAnalyzedByItsOwn() throws Exception {
        IFile one = TestSupport.file(first, "src/main/jasync/one/Counter.jasync", SOURCE.formatted("one"));
        IFile two = TestSupport.file(second, "src/main/jasync/two/Counter.jasync", SOURCE.formatted("two"));
        IDocument docOne = openAndConnect(one);
        IDocument docTwo = openAndConnect(two);

        assertEquals("one server for the workspace", 1, ServerControl.wrappers().size());
        assertHighlights(docOne, SOURCE.formatted("one"), "doubled");
        assertHighlights(docTwo, SOURCE.formatted("two"), "doubled");

        // Definition in each project goes to the declaration in the same project.
        for (IFile file : new IFile[] { one, two }) {
            IDocument document = document(TestSupport.open(file));
            String text = SOURCE.formatted(file == one ? "one" : "two");
            var answer = ask(document, (w, s) -> s.getTextDocumentService().definition(new DefinitionParams(
                    new TextDocumentIdentifier(uri(document)),
                    TestSupport.position(text, text.indexOf("await count(n)") + 8))));
            assertNotNull(file.getFullPath().toString(), answer);
            var uris = answer.isLeft() ? answer.getLeft().stream().map(l -> l.getUri()).toList()
                    : answer.getRight().stream().map(l -> l.getTargetUri()).toList();
            assertEquals(file.getFullPath().toString(), 1, uris.size());
            assertTrue(uris.get(0), uris.get(0).contains(file.getProject().getName()));
        }
    }

    @Test
    public void a2_aProjectCreatedAfterTheServerStartedIsAnalyzedToo() throws Exception {
        late = TestSupport.javaProject("lifecycle-late");
        IFile file = TestSupport.file(late, "src/main/jasync/late/Counter.jasync", SOURCE.formatted("late"));
        IDocument document = openAndConnect(file);
        assertHighlights(document, SOURCE.formatted("late"), "doubled");
        assertEquals(1, ServerControl.wrappers().size());
    }

    @Test
    public void b1_aNewFileThatTheOpenDocumentNeedsClearsItsErrorWithoutATouchOfTheEditor() throws Exception {
        String user = """
                package watch;

                public class User {
                    public async java.util.concurrent.CompletableFuture<Integer> use() {
                        return await new Provider().value();
                    }
                }
                """;
        IFile userFile = TestSupport.file(first, "src/main/jasync/watch/User.jasync", user);
        openAndConnect(userFile);
        assertTrue("Provider does not exist yet: " + TestSupport.markers(userFile),
                TestSupport.until(() -> TestSupport.hasMarkers(userFile), 120));

        // Created outside the editors; only the file watcher can tell the server.
        TestSupport.file(first, "src/main/jasync/watch/Provider.jasync", """
                package watch;

                public class Provider {
                    public async java.util.concurrent.CompletableFuture<Integer> value() {
                        return 1;
                    }
                }
                """);
        assertTrue("the error stays: " + TestSupport.markers(userFile),
                TestSupport.until(() -> !TestSupport.hasMarkers(userFile), 120));
    }

    @Test
    public void c1_theCommandsAreDefinedAndHandled() {
        ICommandService commands = PlatformUI.getWorkbench().getService(ICommandService.class);
        for (String id : new String[] { "javaasync.eclipse.restartServer", "javaasync.eclipse.showOutput" }) {
            Command command = commands.getCommand(id);
            assertTrue(id, command.isDefined());
            assertTrue(id, command.isHandled());
        }
    }

    @Test
    public void c2_showOutputOpensTheJavaAsyncConsole() throws Exception {
        IHandlerService handlers = PlatformUI.getWorkbench().getService(IHandlerService.class);
        TestSupport.ui(() -> handlers.executeCommand("javaasync.eclipse.showOutput", null));
        assertTrue(TestSupport.ui(() -> PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage()
                .findView("org.eclipse.ui.console.ConsoleView") != null));
        String text = JavaAsyncConsole.text();
        assertTrue(text, text.contains("Language server: "));
        assertTrue(text, text.contains("Runtime: "));
    }

    @Test
    public void d1_restartServerStartsANewProcessThatAnswersForTheOpenDocuments() throws Exception {
        LanguageServerWrapper wrapper = ServerControl.wrappers().get(0);
        long before = wrapper.getProcessHandle().pid();
        IFile file = first.getFile("src/main/jasync/one/Counter.jasync");
        IDocument document = document(TestSupport.open(file));

        IHandlerService handlers = PlatformUI.getWorkbench().getService(IHandlerService.class);
        TestSupport.ui(() -> handlers.executeCommand("javaasync.eclipse.restartServer", null));

        assertTrue("no new process", TestSupport.until(() -> {
            List<LanguageServerWrapper> now = ServerControl.wrappers();
            ProcessHandle handle = now.isEmpty() ? null : now.get(0).getProcessHandle();
            return handle != null && handle.pid() != before && now.get(0).isActive();
        }, 120));
        assertTrue("the old process is still running",
                TestSupport.until(() -> !ProcessHandle.of(before).map(ProcessHandle::isAlive).orElse(false), 30));
        assertTrue("the new server does not know the open document", TestSupport.until(() -> {
            try {
                return ask(document, (w, s) -> s.getTextDocumentService().documentSymbol(
                        new org.eclipse.lsp4j.DocumentSymbolParams(new TextDocumentIdentifier(uri(document))))).size() > 0;
            } catch (Exception e) {
                return false;
            }
        }, 120));
        assertHighlights(document, SOURCE.formatted("one"), "doubled");
    }
}

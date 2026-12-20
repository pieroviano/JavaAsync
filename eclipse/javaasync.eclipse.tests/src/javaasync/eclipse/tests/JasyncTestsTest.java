package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.document;
import static javaasync.eclipse.tests.TestSupport.until;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.DebugStartup;
import javaasync.eclipse.GeneratedRedirect;
import javaasync.eclipse.Notifications;
import javaasync.eclipse.Startup;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.ui.JavaUI;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Phase 6: tests written in .jasync. With m2e, {@code src/test/jasync} is generated into the test sources and JDT
 * compiles them; the JUnit launcher runs them like Java tests; a line of the failure trace opens the .jasync line.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class JasyncTestsTest {

    static final String TEST = "src/test/jasync/demo/GreeterTest.jasync";
    static final String GENERATED_TEST = "target/generated-test-sources/javaasync/demo/GreeterTest.java";

    static IProject project;
    static IFile source;
    static IFile generated;

    @BeforeClass
    public static void importProject() throws Exception {
        TestSupport.autoBuildOff();
        Notifications.setSink((severity, message) -> {
        });
        Startup.install();
        DebugStartup.install();
        GeneratedRedirect.install();
        MavenProjectTest.work = Files.createTempDirectory("javaasync-m2e-tests-");
        project = MavenProjectTest.importMaven("m2e-jasync-tests", null);
        source = project.getFile(TEST);
        generated = project.getFile(GENERATED_TEST);
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        Notifications.setSink(null);
        if (project != null && project.exists()) {
            project.delete(false, true, null);
        }
    }

    private static String generatedText() {
        try {
            generated.refreshLocal(IResource.DEPTH_ZERO, null);
            return generated.exists() ? new String(generated.getContents().readAllBytes(), generated.getCharset()) : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Edits the test in its editor and saves, so that the server generates it. */
    private static void rewrite(String from, String to) throws Exception {
        IEditorPart editor = TestSupport.open(source);
        assertNotNull(TestSupport.ask(document(editor), (w, s) -> CompletableFuture.completedFuture(s)));
        String text = document(editor).get();
        assertTrue(from, text.contains(from));
        TestSupport.setText(editor, text.replace(from, to));
        TestSupport.save(editor);
        assertTrue("the generated test does not have " + to, until(() -> generatedText().contains(to), 120));
        TestSupport.closeEditors();
    }

    @Test
    public void a1_theTestInJasyncIsGeneratedIntoTheTestSourcesAndCompiles() throws Exception {
        TestSupport.build(project);
        assertTrue("m2e did not generate the test", until(() -> generatedText().contains("class GreeterTest")
                && generated.isDerived(), 120));
        TestSupport.build(project);
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_ERROR));
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_WARNING));
        IType type = JavaCore.create(project).findType("demo.GreeterTest");
        assertNotNull("JDT does not know the generated test class", type);
        assertEquals(generated, type.getResource());
    }

    @Test
    public void b1_theJunitLauncherRunsTheGeneratedTestAndItPasses() throws Exception {
        TestSupport.build(project);
        JunitSupport.Run run = JunitSupport.run(project.getName(), "demo.GreeterTest", JunitSupport.JUNIT6, 240);
        assertTrue("the session did not finish", run.finished());
        JunitSupport.Case greets = run.find("greetsTwice");
        assertNotNull("no result for greetsTwice: " + run.output(), greets);
        assertTrue("greetsTwice failed: " + greets.trace(), greets.passed());
    }

    @Test
    public void c1_aFailureTraceFrameOpensTheJasyncLineThroughTheRedirect() throws Exception {
        rewrite("Hello, Hello, Ada", "Hello, Hello, Nobody");
        TestSupport.build(project);
        JunitSupport.Run run = JunitSupport.run(project.getName(), "demo.GreeterTest", JunitSupport.JUNIT6, 240);
        assertTrue("the session did not finish", run.finished());
        JunitSupport.Case greets = run.find("greetsTwice");
        assertNotNull("no result for greetsTwice: " + run.output(), greets);
        assertTrue("greetsTwice should fail", !greets.passed());

        // The trace has the line numbers of the class file, which are lines of the generated Java.
        int traceLine = greets.lineOfFrame("GreeterTest.java");
        assertTrue("no GreeterTest.java frame in the trace:\n" + greets.trace(), traceLine > 0);
        String generatedText = generatedText();
        String generatedLine = generatedText.lines().skip(traceLine - 1).findFirst().orElse("");
        assertTrue("the frame is at the assertion in the generated Java: " + generatedLine, generatedLine.contains("assertEquals"));

        doubleClickTraceFrame("demo.GreeterTest", traceLine);

        String sourceText = Files.readString(Path.of(source.getLocation().toString()));
        int expectedLine = (int) sourceText.substring(0, sourceText.indexOf("assertEquals(")).chars().filter(c -> c == '\n').count();
        assertTrue("the .jasync file opens at the assertion line " + (expectedLine + 1) + "; open: " + openFile()
                + " " + selectedLine(), until(() -> source.equals(openFile()) && selectedLine() == expectedLine, 30));
        assertTrue("the generated editor closes", until(() -> !generatedOpen(), 10));
    }

    @Test
    public void d1_aTestThatPassesAgainRunsGreenAfterTheEditIsUndone() throws Exception {
        rewrite("Hello, Hello, Nobody", "Hello, Hello, Ada");
        TestSupport.build(project);
        JunitSupport.Run run = JunitSupport.run(project.getName(), "demo.GreeterTest", JunitSupport.JUNIT6, 240);
        JunitSupport.Case greets = run.find("greetsTwice");
        assertNotNull("no result for greetsTwice: " + run.output(), greets);
        assertTrue("greetsTwice failed: " + greets.trace(), greets.passed());
    }

    /**
     * What a double-click on a frame of the JUnit view's failure trace does: it opens the type in the Java editor and
     * selects the frame's line. (The view's own action is internal API.)
     */
    private static void doubleClickTraceFrame(String className, int line) throws Exception {
        IJavaProject java = JavaCore.create(project);
        IType type = java.findType(className);
        assertNotNull(className, type);
        TestSupport.ui(() -> {
            IEditorPart editor = JavaUI.openInEditor(type);
            if (editor instanceof ITextEditor text) {
                IDocument document = text.getDocumentProvider().getDocument(text.getEditorInput());
                text.selectAndReveal(document.getLineOffset(line - 1), document.getLineLength(line - 1));
            }
            return null;
        });
    }

    private static IFile openFile() {
        try {
            return TestSupport.ui(() -> {
                IEditorPart editor = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getActiveEditor();
                return editor != null && editor.getEditorInput() instanceof IFileEditorInput input ? input.getFile() : null;
            });
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean generatedOpen() {
        try {
            return TestSupport.ui(() -> {
                for (var reference : PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getEditorReferences()) {
                    if (reference.getEditorInput() instanceof IFileEditorInput input && input.getFile().equals(generated)) {
                        return true;
                    }
                }
                return false;
            });
        } catch (Exception e) {
            return true;
        }
    }

    private static int selectedLine() {
        try {
            return TestSupport.ui(() -> {
                IEditorPart editor = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getActiveEditor();
                return editor instanceof ITextEditor text && text.getSelectionProvider().getSelection() instanceof ITextSelection selection
                        ? selection.getStartLine() : -1;
            });
        } catch (Exception e) {
            return -1;
        }
    }
}

package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.ask;
import static javaasync.eclipse.tests.TestSupport.document;
import static javaasync.eclipse.tests.TestSupport.until;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.GeneratedRedirect;
import javaasync.eclipse.GeneratedSources;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.Preferences;
import javaasync.eclipse.ServerControl;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.JavaRuntime;
import org.eclipse.jdt.ui.JavaUI;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** Open Declaration on generated Java lands in the .jasync file, at the mapped line. */
public class GeneratedRedirectTest {

    static final String SOURCE = """
            package nav;

            import java.util.concurrent.CompletableFuture;

            public class Greeter {
                public async CompletableFuture<String> greet(String name) {
                    String text = await CompletableFuture.completedFuture("Hello, " + name);
                    return text + "!";
                }
            }
            """;

    static IProject project;
    static IFile source;
    static IFile generated;
    static IJavaProject java;

    @BeforeClass
    public static void generate() throws Exception {
        TestSupport.autoBuildOff();
        GeneratedRedirect.install();
        project = TestSupport.javaProject("navigation");
        // The folder that the project sync (ProjectLayout) also takes as the generated root: its configuration agrees.
        TestSupport.folder(project, "target/generated-sources/javaasync");
        java = JavaCore.create(project);
        java.setRawClasspath(new IClasspathEntry[] {
                JavaCore.newSourceEntry(project.getFolder("src/main/java").getFullPath()),
                JavaCore.newSourceEntry(project.getFolder("target/generated-sources/javaasync").getFullPath()),
                JavaRuntime.getDefaultJREContainerEntry() }, project.getFolder("bin").getFullPath(), null);
        source = TestSupport.file(project, "src/main/jasync/nav/Greeter.jasync", SOURCE);

        // Start the server on the source, tell it where to generate, and generate.
        IDocument document = document(TestSupport.open(source));
        // A server that is already running has inferred a project from the opened file. A new one starts with the
        // project as a workspace folder, as it does for a user.
        assertNotNull(ask(document, (w, s) -> CompletableFuture.completedFuture(s)));
        long before = ServerControl.wrappers().get(0).getProcessHandle().pid();
        ServerControl.restart();
        assertTrue("no new server process", until(() -> {
            var now = ServerControl.wrappers();
            return !now.isEmpty() && now.get(0).isActive() && now.get(0).getProcessHandle().pid() != before;
        }, 120));
        String root = project.getLocation().toFile().toURI().toString();
        ask(document, (w, s) -> {
            JavaAsyncApi.ProjectConfig config = new JavaAsyncApi.ProjectConfig(root);
            config.sourceRoots = List.of(project.getFolder("src/main/jasync").getLocation().toString());
            config.generatedRoot = project.getFolder("target/generated-sources/javaasync").getLocation().toString();
            ((JavaAsyncApi) s).configure(new JavaAsyncApi.ConfigureParams(List.of(config)));
            return CompletableFuture.completedFuture(true);
        });
        JavaAsyncApi.GenerateAllResult result = ask(document, (w, s) -> ((JavaAsyncApi) s).generateAll());
        assertNotNull(result);
        assertEquals("failed: " + result.failedUris, 0, result.failed);
        assertEquals("generated", 1, result.generated);
        project.refreshLocal(IResource.DEPTH_INFINITE, null);
        generated = project.getFile("target/generated-sources/javaasync/nav/Greeter.java");
        assertTrue("generated", generated.exists());
        assertTrue(until(() -> GeneratedSources.isGenerated(generated), 10));
        TestSupport.closeEditors();
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        if (project != null && project.exists()) {
            // On Windows the server can still hold the generated file for a moment.
            for (int attempt = 1;; attempt++) {
                try {
                    project.delete(true, true, null);
                    break;
                } catch (org.eclipse.core.runtime.CoreException e) {
                    if (attempt == 5) {
                        throw e;
                    }
                    Thread.sleep(1000);
                }
            }
        }
    }

    @After
    public void reset() throws Exception {
        Preferences.set(Preferences.REDIRECT_GENERATED, null);
        GeneratedRedirect.unsuppress(generated);
        TestSupport.closeEditors();
    }

    private static IMethod greet() throws Exception {
        assertTrue(until(() -> {
            try {
                return java.findType("nav.Greeter") != null;
            } catch (Exception e) {
                return false;
            }
        }, 20));
        IType type = java.findType("nav.Greeter");
        return type.getMethods()[0];
    }

    /** What Open Declaration does: open the editor on the element, then reveal the element in it. */
    private static void openDeclaration() throws Exception {
        IMethod method = greet();
        TestSupport.ui(() -> {
            IEditorPart editor = JavaUI.openInEditor(method);
            JavaUI.revealInEditor(editor, (org.eclipse.jdt.core.IJavaElement) method);
            return null;
        });
    }

    private static List<IFile> openFiles() throws Exception {
        return TestSupport.ui(() -> {
            List<IFile> files = new java.util.ArrayList<>();
            for (IEditorReference reference : PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage()
                    .getEditorReferences()) {
                if (reference.getEditorInput() instanceof IFileEditorInput input) {
                    files.add(input.getFile());
                }
            }
            return files;
        });
    }

    private static boolean opened(IFile file) {
        try {
            return openFiles().contains(file);
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    public void sourceLocationOfTheServerMapsTheGeneratedLine() throws Exception {
        String text = TestSupport.read(generated);
        int line = (int) text.substring(0, text.indexOf("greet(")).chars().filter(c -> c == '\n').count();
        JavaAsyncApi.LineLocation location = GeneratedSources.sourceLocation(generated, line);
        assertNotNull(location);
        assertTrue(location.uri, location.uri.endsWith("Greeter.jasync"));
        assertEquals(SOURCE.substring(0, SOURCE.indexOf("greet(")).chars().filter(c -> c == '\n').count(), location.line);
    }

    @Test
    public void mapFilesAnswerWhenTheServerCannot() throws Exception {
        String text = TestSupport.read(generated);
        int line = (int) text.substring(0, text.indexOf("greet(")).chars().filter(c -> c == '\n').count();
        JavaAsyncApi.LineLocation location = GeneratedSources.fromMapFiles(generated, line);
        assertNotNull(location);
        assertTrue(location.uri, location.uri.endsWith("src/main/jasync/nav/Greeter.jasync"));
        assertEquals(SOURCE.substring(0, SOURCE.indexOf("greet(")).chars().filter(c -> c == '\n').count(), location.line);
        assertEquals("beyond the file", null, GeneratedSources.fromMapFiles(generated, 10_000));
    }

    @Test
    public void openDeclarationOnGeneratedJavaOpensTheSourceAtTheMappedLine() throws Exception {
        openDeclaration();
        assertTrue("the source opens", until(() -> opened(source), 30));
        assertTrue("the generated editor closes", until(() -> !opened(generated), 10));

        // The cursor is on the method name of the .jasync line, once the editor is ready.
        int expectedLine = (int) SOURCE.substring(0, SOURCE.indexOf("greet(")).chars().filter(c -> c == '\n').count();
        assertTrue("the selection is the mapped word", until(() -> {
            try {
                return TestSupport.ui(() -> {
                    IEditorPart editor = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getActiveEditor();
                    ITextSelection selection = (ITextSelection) ((ITextEditor) editor).getSelectionProvider().getSelection();
                    return editor.getEditorInput() instanceof IFileEditorInput input && input.getFile().equals(source)
                            && selection.getStartLine() == expectedLine && "greet".equals(selection.getText());
                });
            } catch (Exception e) {
                return false;
            }
        }, 10));
    }

    @Test
    public void aGeneratedFileOpenedPlainStays() throws Exception {
        TestSupport.open(generated);
        Thread.sleep(3000);
        assertTrue("still open", opened(generated));
        assertFalse(opened(source));
    }

    @Test
    public void thePreferenceTurnsTheRedirectOff() throws Exception {
        Preferences.set(Preferences.REDIRECT_GENERATED, false);
        openDeclaration();
        Thread.sleep(3000);
        assertTrue("stays", opened(generated));
        assertFalse(opened(source));
    }

    @Test
    public void aFileOpenedOnPurposeStaysWhenItIsActivatedAgainLater() throws Exception {
        GeneratedRedirect.suppress(generated);
        IEditorPart kept = TestSupport.open(generated);
        Thread.sleep(6500); // the 5 s of the suppression are over
        TestSupport.open(source);
        TestSupport.ui(() -> {
            ITextEditor text = (ITextEditor) kept;
            text.selectAndReveal(document(kept).getLineOffset(8), 0);
            text.getSite().getPage().activate(kept);
            return null;
        });
        Thread.sleep(3000);
        assertTrue("stays", opened(generated));
    }

    @Test
    public void aSuppressedFileStaysOpen() throws Exception {
        GeneratedRedirect.suppress(generated);
        openDeclaration();
        Thread.sleep(3000);
        assertTrue("stays", opened(generated));
        assertFalse(opened(source));
    }
}

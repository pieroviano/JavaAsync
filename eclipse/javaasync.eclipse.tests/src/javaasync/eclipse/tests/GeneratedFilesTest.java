package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.document;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.GeneratedCommands;
import javaasync.eclipse.GeneratedEditors;
import javaasync.eclipse.GeneratedFiles;
import javaasync.eclipse.GeneratedFolders;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.Notifications;
import javaasync.eclipse.Startup;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.text.TextSelection;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.handlers.IHandlerService;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Phase 3: a JDT project with .jasync files. The server generates on save; the plugin refreshes the generated folder and
 * marks the files derived, so that JDT compiles them and a Java caller sees the generated class.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class GeneratedFilesTest {

    static final String COUNTER = """
            package gen;

            public class Counter {
                public async java.util.concurrent.CompletableFuture<Integer> count(int n) {
                    int doubled = await java.util.concurrent.CompletableFuture.completedFuture(n * 2);
                    return doubled + 1;
                }

                public async java.util.concurrent.CompletableFuture<Integer> ignores(String who, int n) {
                    int a = await java.util.concurrent.CompletableFuture.completedFuture(n);
                    return a;
                }
            }
            """;

    static final String CALLER = """
            package gen;

            public class Caller {
                public static java.util.concurrent.CompletableFuture<Integer> call() {
                    return new Counter().count(2);
                }
            }
            """;

    static IProject project;
    static IFile source;
    static IFile caller;
    static IFile generated;
    static IEditorPart editor;
    static final List<String> MESSAGES = new ArrayList<>();

    @BeforeClass
    public static void createProject() throws Exception {
        TestSupport.autoBuildOff();
        Notifications.setSink((severity, message) -> MESSAGES.add(severity + ": " + message));
        Startup.install();
        project = TestSupport.javaProject("generated-files", "17");
        source = TestSupport.file(project, "src/main/jasync/gen/Counter.jasync", COUNTER);
        caller = TestSupport.file(project, "src/main/java/gen/Caller.java", CALLER);
        generated = project.getFile("target/generated-sources/javaasync/gen/Counter.java");
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        Notifications.setSink(null);
        if (project != null && project.exists()) {
            // On Windows the server can still hold a generated file for a moment.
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

    private static void saveWithText(String text) throws Exception {
        TestSupport.setText(editor, text);
        TestSupport.save(editor);
    }

    private static String consoleTail() {
        String text = javaasync.eclipse.JavaAsyncConsole.text();
        return "\n--- console ---\n" + text.substring(Math.max(0, text.length() - 4000));
    }

    private static boolean generatedContains(String text) {
        try {
            return generated.exists() && TestSupport.read(generated).contains(text);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasGeneratedMarkerOnClassPath() throws Exception {
        for (IClasspathEntry entry : JavaCore.create(project).getRawClasspath()) {
            if (entry.getEntryKind() == IClasspathEntry.CPE_SOURCE && entry.getPath().toString().endsWith("target/generated-sources/javaasync")) {
                return GeneratedFolders.hasIgnoreOptionalProblems(entry);
            }
        }
        return false;
    }

    @Test
    public void a1_openingAJasyncFileOfAPlainProjectPutsTheGeneratedFolderOnItsClassPath() throws Exception {
        editor = TestSupport.open(source);
        assertNotNull(TestSupport.ask(document(editor), (w, s) -> CompletableFuture.completedFuture(s)));
        IJavaProject java = JavaCore.create(project);
        assertTrue("no generated source folder", TestSupport.until(() -> {
            try {
                return GeneratedFolders.hasGeneratedFolder(java, false) && hasGeneratedMarkerOnClassPath();
            } catch (Exception e) {
                return false;
            }
        }, 120));
    }

    @Test
    public void a2_savingGeneratesTheJavaWhichEclipseKnowsAndMarksDerived() throws Exception {
        saveWithText(COUNTER.replace("n * 2", "n * 2 /* saved */"));
        assertTrue("not generated: " + TestSupport.markers(source) + consoleTail(),
                TestSupport.until(() -> generated.exists() && generated.isDerived() && generatedContains("@javaasync-generated"), 120));
        assertEquals("Counter.jasync", GeneratedFiles.sourceName(generated));
        assertTrue("the .jasyncmap and .smap next to it are derived too",
                project.getFile("target/generated-sources/javaasync/gen/Counter.java.jasyncmap").isDerived());
    }

    @Test
    public void a3_aJavaCallerCompilesAgainstTheGeneratedClassAndHasNoWarningsFromTheGeneratedFile() throws Exception {
        TestSupport.build(project);
        assertEquals(List.of(), TestSupport.problems(caller, IMarker.SEVERITY_ERROR));
        assertEquals("ECJ's optional warnings are hidden in the generated folder", List.of(),
                TestSupport.problems(generated, IMarker.SEVERITY_WARNING));
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_ERROR));
    }

    @Test
    public void a4_theSameFileWithoutTheAttributeDoesGetWarnings() throws Exception {
        // The control for a3: a project that the plugin does not touch (no .jasync file) compiles a copy of the file.
        IProject control = TestSupport.javaProject("generated-control", "17");
        try {
            IJavaProject java = JavaCore.create(control);
            TestSupport.folder(control, "gen-src/gen");
            IFile copy = TestSupport.file(control, "gen-src/gen/Counter.java", TestSupport.read(generated));
            java.setRawClasspath(new IClasspathEntry[] { JavaCore.newSourceEntry(control.getFolder("gen-src").getFullPath()),
                    org.eclipse.jdt.launching.JavaRuntime.getDefaultJREContainerEntry() }, control.getFolder("bin").getFullPath(), null);
            TestSupport.build(control);
            assertEquals(List.of(), TestSupport.problems(copy, IMarker.SEVERITY_ERROR));
            assertFalse("ECJ should warn about the generated code without the attribute",
                    TestSupport.problems(copy, IMarker.SEVERITY_WARNING).isEmpty());
        } finally {
            control.delete(true, true, null);
        }
    }

    @Test
    public void b1_renamingAnAsyncMethodGivesTheCallerAJdtError() throws Exception {
        saveWithText(COUNTER.replace("count(", "tally("));
        assertTrue("the generated Java still has count: " + TestSupport.markers(source),
                TestSupport.until(() -> generatedContains("tally("), 120));
        TestSupport.build(project);
        List<String> errors = TestSupport.problems(caller, IMarker.SEVERITY_ERROR);
        assertEquals(errors.toString(), 1, errors.size());
        assertTrue(errors.toString(), errors.get(0).contains("count"));
        // And back.
        saveWithText(COUNTER);
        assertTrue(TestSupport.until(() -> generatedContains("count("), 120));
        TestSupport.build(project);
        assertEquals(List.of(), TestSupport.problems(caller, IMarker.SEVERITY_ERROR));
    }

    @Test
    public void c1_theGeneratedFileOpensReadOnlyWithABanner() throws Exception {
        IEditorPart java = TestSupport.open(generated);
        assertTrue("no banner", TestSupport.until(() -> {
            try {
                ISourceViewer viewer = GeneratedEditors.viewer(java);
                var iterator = viewer.getAnnotationModel().getAnnotationIterator();
                boolean banner = false;
                while (iterator.hasNext()) {
                    banner |= iterator.next() instanceof GeneratedEditors.Banner;
                }
                return banner && !TestSupport.ui(() -> viewer.getTextWidget().getEditable());
            } catch (Exception e) {
                return false;
            }
        }, 60));
        TestSupport.closeEditors();
        editor = TestSupport.open(source);
    }

    private static int lineOf(IDocument document, String text) throws Exception {
        return document.getLineOfOffset(document.get().indexOf(text));
    }

    private static void select(IEditorPart part, int line) throws Exception {
        ITextEditor text = (ITextEditor) part;
        IDocument document = document(part);
        TestSupport.ui(() -> {
            text.getSelectionProvider().setSelection(new TextSelection(document.getLineOffset(line), 0));
            return null;
        });
    }

    private static IEditorPart activeEditor() throws Exception {
        return TestSupport.ui(() -> PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getActiveEditor());
    }

    @Test
    public void d1_showGeneratedJavaOpensTheJavaAtTheMatchingLine() throws Exception {
        editor = TestSupport.open(source);
        select(editor, lineOf(document(editor), "return doubled"));
        IHandlerService handlers = PlatformUI.getWorkbench().getService(IHandlerService.class);
        TestSupport.ui(() -> handlers.executeCommand("javaasync.eclipse.showGeneratedJava", null));
        assertTrue("the Java did not open: " + MESSAGES, TestSupport.until(() -> {
            try {
                return generated.equals(org.eclipse.ui.ide.ResourceUtil.getFile(activeEditor().getEditorInput()));
            } catch (Exception e) {
                return false;
            }
        }, 120));
        IEditorPart java = activeEditor();
        ITextSelection selection = (ITextSelection) TestSupport.ui(() -> ((ITextEditor) java).getSelectionProvider().getSelection());
        String line = document(java).get(document(java).getLineOffset(selection.getStartLine()),
                document(java).getLineLength(selection.getStartLine()));
        assertTrue("the cursor is on: " + line, line.contains("doubled"));
    }

    @Test
    public void d2_openSourceOpensTheJasyncFileAtTheMatchingLine() throws Exception {
        // A generated file opened plain and then clicked into is not redirected to its source (GeneratedRedirect).
        javaasync.eclipse.GeneratedRedirect.suppress(generated);
        IEditorPart java = TestSupport.open(generated);
        select(java, lineOf(document(java), "doubled + 1"));
        IHandlerService handlers = PlatformUI.getWorkbench().getService(IHandlerService.class);
        TestSupport.ui(() -> handlers.executeCommand("javaasync.eclipse.openSource", null));
        assertTrue("the source did not open: " + MESSAGES, TestSupport.until(() -> {
            try {
                return source.equals(org.eclipse.ui.ide.ResourceUtil.getFile(activeEditor().getEditorInput()));
            } catch (Exception e) {
                return false;
            }
        }, 120));
        IEditorPart jasync = activeEditor();
        ITextSelection selection = (ITextSelection) TestSupport.ui(() -> ((ITextEditor) jasync).getSelectionProvider().getSelection());
        assertEquals(lineOf(document(jasync), "return doubled"), selection.getStartLine());
    }

    @Test
    public void e1_regenerateAllWritesTheFilesAgainAndEclipseSeesThem() throws Exception {
        java.nio.file.Path onDisk = generated.getLocation().toFile().toPath();
        Files.delete(onDisk);
        generated.refreshLocal(IResource.DEPTH_ZERO, null);
        assertFalse(generated.exists());
        JavaAsyncApi.GenerateAllResult result = GeneratedCommands.regenerateAll(null);
        assertTrue(GeneratedCommands.describe(result), result.generated >= 1);
        assertEquals(GeneratedCommands.describe(result), 0, result.failed);
        assertTrue(generated.exists());
        assertTrue(generated.isDerived());
    }

    @Test
    public void e2_regenerateAllNamesTheFilesWithErrors() throws Exception {
        IFile broken = TestSupport.file(project, "src/main/jasync/gen/Broken.jasync", "package gen;\n\npublic class Broken {\n    int x = ;\n}\n");
        IEditorPart brokenEditor = TestSupport.open(broken);
        assertNotNull(TestSupport.ask(document(brokenEditor), (w, s) -> CompletableFuture.completedFuture(s)));
        JavaAsyncApi.GenerateAllResult result = GeneratedCommands.regenerateAll(null);
        assertTrue(GeneratedCommands.describe(result), result.failed >= 1);
        assertTrue(GeneratedCommands.describe(result), GeneratedCommands.describe(result).contains("Broken.jasync"));
        TestSupport.closeEditors();
        broken.delete(true, null);
    }

    @Test
    public void e3_openSourceStartsTheServerWhenNoJasyncEditorIsOpen() throws Exception {
        TestSupport.closeEditors();
        assertTrue("the server did not stop", TestSupport.until(
                () -> javaasync.eclipse.ServerControl.wrappers().stream().noneMatch(w -> w.isActive()), 60));
        String text = TestSupport.read(generated);
        int line = (int) text.substring(0, text.indexOf("doubled + 1")).chars().filter(c -> c == '\n').count();
        GeneratedCommands.Location location = GeneratedCommands.sourceLocation(generated, line);
        assertNotNull(location);
        assertEquals(source, location.file());
    }

    @Test
    public void f1_theGeneratedFolderAttributeComesBackAfterTheClassPathIsRewritten() throws Exception {
        IJavaProject java = JavaCore.create(project);
        IClasspathEntry[] entries = java.getRawClasspath().clone();
        for (int i = 0; i < entries.length; i++) {
            if (GeneratedFolders.isGenerated(entries[i])) {
                // What an Update Project does: a new entry without our attribute.
                entries[i] = JavaCore.newSourceEntry(entries[i].getPath());
            }
        }
        java.setRawClasspath(entries, null);
        assertTrue("the attribute did not come back", TestSupport.until(() -> {
            try {
                return hasGeneratedMarkerOnClassPath();
            } catch (Exception e) {
                return false;
            }
        }, 60));
    }
}

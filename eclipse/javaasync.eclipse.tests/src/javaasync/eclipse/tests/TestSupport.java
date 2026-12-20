package javaasync.eclipse.tests;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IWorkspaceDescription;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.JavaRuntime;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.jface.text.source.SourceViewerConfiguration;
import org.eclipse.lsp4e.LanguageServers;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.texteditor.AbstractTextEditor;
import org.eclipse.ui.texteditor.ITextEditor;

/** Helpers for the tests that run in a workbench (the UI thread is not the test thread: useUIThread=false). */
final class TestSupport {

    static final String DIAGNOSTIC_MARKER = "org.eclipse.lsp4e.diagnostic";

    private TestSupport() {
    }

    static <T> T ui(Callable<T> call) throws Exception {
        Display display = PlatformUI.getWorkbench().getDisplay();
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        display.syncExec(() -> {
            try {
                result.set(call.call());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        if (error.get() != null) {
            throw new Exception(error.get());
        }
        return result.get();
    }

    static boolean until(BooleanSupplier condition, int seconds) throws InterruptedException {
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            try {
                if (condition.getAsBoolean()) {
                    return true;
                }
            } catch (RuntimeException e) {
                // Not yet: try again.
            }
            Thread.sleep(200);
        }
        return false;
    }

    static void autoBuildOff() throws Exception {
        IWorkspaceDescription description = ResourcesPlugin.getWorkspace().getDescription();
        description.setAutoBuilding(false);
        ResourcesPlugin.getWorkspace().setDescription(description);
    }

    /** A Java project with the Maven layout: src/main/java for Java, src/main/jasync for .jasync files. */
    static IProject javaProject(String name) throws Exception {
        IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
        project.create(null);
        project.open(null);
        IProjectDescription description = project.getDescription();
        description.setNatureIds(new String[] { JavaCore.NATURE_ID });
        project.setDescription(description, null);
        folder(project, "src/main/java");
        folder(project, "src/main/jasync");
        folder(project, "bin");
        IJavaProject java = JavaCore.create(project);
        java.setRawClasspath(new IClasspathEntry[] {
                JavaCore.newSourceEntry(project.getFolder("src/main/java").getFullPath()),
                JavaRuntime.getDefaultJREContainerEntry() }, project.getFolder("bin").getFullPath(), null);
        return project;
    }

    static IFolder folder(IProject project, String path) throws Exception {
        IFolder folder = project.getFolder(path);
        List<IFolder> missing = new ArrayList<>();
        for (IResource r = folder; r instanceof IFolder f && !f.exists(); r = f.getParent()) {
            missing.add(0, f);
        }
        for (IFolder f : missing) {
            f.create(true, true, null);
        }
        return folder;
    }

    static IFile file(IProject project, String path, String text) throws Exception {
        IPath p = new Path(path);
        if (p.segmentCount() > 1) {
            folder(project, p.removeLastSegments(1).toString());
        }
        IFile file = project.getFile(p);
        file.create(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), true, null);
        return file;
    }

    static IEditorPart open(IFile file) throws Exception {
        return ui(() -> {
            IWorkbenchPage page = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage();
            return IDE.openEditor(page, file);
        });
    }

    static IDocument document(IEditorPart editor) {
        ITextEditor text = (ITextEditor) editor;
        return text.getDocumentProvider().getDocument(editor.getEditorInput());
    }

    static Object invoke(Object target, String method) throws Exception {
        Method m = AbstractTextEditor.class.getDeclaredMethod(method);
        m.setAccessible(true);
        return m.invoke(target);
    }

    static ISourceViewer viewer(IEditorPart editor) throws Exception {
        return (ISourceViewer) invoke(editor, "getSourceViewer");
    }

    static SourceViewerConfiguration configuration(IEditorPart editor) throws Exception {
        return (SourceViewerConfiguration) invoke(editor, "getSourceViewerConfiguration");
    }

    /** Asks the first language server of the document; the request runs when the server is ready. */
    static <T> T ask(IDocument document, BiFunction<org.eclipse.lsp4e.LanguageServerWrapper, LanguageServer, CompletableFuture<T>> request)
            throws Exception {
        return LanguageServers.forDocument(document).computeFirst(request).get(120, TimeUnit.SECONDS).orElse(null);
    }

    static Position position(String text, int offset) {
        int line = 0;
        int column = 0;
        for (int i = 0; i < offset; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                column = 0;
            } else {
                column++;
            }
        }
        return new Position(line, column);
    }

    static String markers(IFile file) {
        try {
            StringBuilder text = new StringBuilder();
            for (IMarker m : file.findMarkers(DIAGNOSTIC_MARKER, true, IResource.DEPTH_ZERO)) {
                text.append(m.getAttribute(IMarker.MESSAGE, "")).append(" | ");
            }
            return text.toString();
        } catch (Exception e) {
            return e.toString();
        }
    }

    static boolean hasMarkers(IFile file) {
        try {
            return file.findMarkers(DIAGNOSTIC_MARKER, true, IResource.DEPTH_ZERO).length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    static void closeEditors() throws Exception {
        ui(() -> {
            PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().closeAllEditors(false);
            return null;
        });
    }

    /** Like {@link #javaProject(String)}, with the compiler compliance of a project that targets this Java release. */
    static IProject javaProject(String name, String release) throws Exception {
        IProject project = javaProject(name);
        IJavaProject java = JavaCore.create(project);
        java.setOption(JavaCore.COMPILER_COMPLIANCE, release);
        java.setOption(JavaCore.COMPILER_SOURCE, release);
        java.setOption(JavaCore.COMPILER_CODEGEN_TARGET_PLATFORM, release);
        return project;
    }

    /** The problem markers of a resource with this severity, as "line: message". */
    static List<String> problems(IResource resource, int severity) throws Exception {
        List<String> result = new ArrayList<>();
        for (IMarker marker : resource.findMarkers(IMarker.PROBLEM, true, IResource.DEPTH_INFINITE)) {
            if (marker.getAttribute(IMarker.SEVERITY, -1) == severity) {
                result.add(marker.getAttribute(IMarker.LINE_NUMBER, 0) + ": " + marker.getAttribute(IMarker.MESSAGE, ""));
            }
        }
        return result;
    }

    static void build(IProject project) throws Exception {
        project.build(org.eclipse.core.resources.IncrementalProjectBuilder.FULL_BUILD, null);
        Job.getJobManager().join(ResourcesPlugin.FAMILY_AUTO_BUILD, null);
    }

    /** Saves the editor on the UI thread; this is what sends didSave to the server. */
    static void save(IEditorPart editor) throws Exception {
        ui(() -> {
            editor.doSave(null);
            return null;
        });
    }

    /** Replaces the whole text of the editor's document. */
    static void setText(IEditorPart editor, String text) throws Exception {
        IDocument document = document(editor);
        ui(() -> {
            document.set(text);
            return null;
        });
    }

    /** The text of a workspace file; closes the stream, which on Windows would block deleting the file. */
    static String read(org.eclipse.core.resources.IFile file) throws Exception {
        try (java.io.InputStream in = file.getContents()) {
            return new String(in.readAllBytes(), file.getCharset());
        }
    }
}

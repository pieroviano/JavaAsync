package javaasync.eclipse;

import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.IDocument;
import org.eclipse.lsp4e.LanguageServerWrapper;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.texteditor.ITextEditor;

/** The commands that work with generated files: Show Generated Java, Open Source and Regenerate All (see {@code generated.ts}). */
public final class GeneratedCommands {

    private static final long TIMEOUT_SECONDS = 120;

    /** A line (0-based) of a file. */
    public record Location(IFile file, int line) {
    }

    private GeneratedCommands() {
    }

    /**
     * Sends a javaasync/* request to the server of the project, starting it if it is stopped: LSP4E stops the server a few
     * seconds after the last {@code .jasync} editor closed, and Open Source is offered in a generated Java editor.
     */
    static <T> T request(IProject project, Function<JavaAsyncApi, CompletableFuture<T>> call) throws Exception {
        LanguageServerWrapper wrapper = null;
        if (project != null) {
            wrapper = GeneratedSources.wrapper(project);
        } else {
            for (LanguageServerWrapper candidate : ServerControl.wrappers()) {
                if (candidate.isActive()) {
                    wrapper = candidate;
                    break;
                }
            }
        }
        if (wrapper == null) {
            throw new IllegalStateException("The JavaAsync language server is not running.");
        }
        return wrapper.<T>execute(server -> call.apply((JavaAsyncApi) server)).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * The generated Java for a line of a {@code .jasync} file (the file must be saved: that generates it). Refreshes the
     * generated folder, so that the file is known to Eclipse. Null if there is none: the file has errors, or it is not in
     * a JavaAsync source folder.
     */
    public static Location generatedLocation(IFile source, int line) throws Exception {
        String uri = uri(source);
        JavaAsyncApi.LineLocation location = request(source.getProject(), api -> api.generatedLocation(new JavaAsyncApi.LineParams(uri, line)));
        return resolve(source.getProject(), location);
    }

    /** The {@code .jasync} line for a line of a generated Java file; null if the server does not know the file. */
    public static Location sourceLocation(IFile generated, int line) throws Exception {
        String uri = uri(generated);
        JavaAsyncApi.LineLocation location;
        try {
            location = request(generated.getProject(), api -> api.sourceLocation(new JavaAsyncApi.LineParams(uri, line)));
        } catch (Exception e) {
            JavaAsyncConsole.log("Open Source: the server could not answer, using the map files: " + e);
            location = null;
        }
        if (location == null || location.uri == null) {
            location = GeneratedSources.fromMapFiles(generated, line);
        }
        return resolve(generated.getProject(), location);
    }

    private static Location resolve(IProject project, JavaAsyncApi.LineLocation location) throws CoreException {
        if (location == null || location.uri == null) {
            return null;
        }
        // The server wrote the file behind Eclipse's back.
        GeneratedFiles.refreshAndMark(project, new NullProgressMonitor());
        IFile file = find(location.uri);
        return file == null ? null : new Location(file, location.line);
    }

    private static IFile find(String uri) {
        IFile[] files = ResourcesPlugin.getWorkspace().getRoot().findFilesForLocationURI(URI.create(uri));
        return files.length == 0 ? null : files[0];
    }

    private static String uri(IFile file) {
        URI uri = org.eclipse.lsp4e.LSPEclipseUtils.toUri(file);
        return uri == null ? file.getLocationURI().toString() : uri.toString();
    }

    /** Regenerates the Java of every {@code .jasync} file that the server knows, then refreshes the generated folders. */
    public static JavaAsyncApi.GenerateAllResult regenerateAll(IProgressMonitor monitor) throws Exception {
        var projects = ProjectLayout.jasyncProjects();
        JavaAsyncApi.GenerateAllResult result = request(projects.isEmpty() ? null : projects.get(0).getProject(),
                JavaAsyncApi::generateAll);
        for (var project : projects) {
            GeneratedFiles.refreshAndMark(project.getProject(), monitor);
        }
        return result;
    }

    /** The text for the end of Regenerate All, as {@code generated.ts} words it. */
    public static String describe(JavaAsyncApi.GenerateAllResult result) {
        String message = "JavaAsync: generated " + result.generated + " file(s)";
        if (result.failed > 0) {
            message += ", " + result.failed + " with errors (see Problems)";
            // The server generates a file only if every .jasync file it needs is free of errors.
            List<String> names = result.failedUris == null ? List.of() : result.failedUris.stream()
                    .map(u -> u.substring(u.lastIndexOf('/') + 1)).toList();
            if (!names.isEmpty()) {
                message += ": " + String.join(", ", names)
                        + ". A file is also not generated when a file that it uses has errors.";
            }
        }
        return message;
    }

    /** Opens the file in an editor at the line (0-based). Call it on the UI thread. */
    public static IEditorPart reveal(Location location) throws PartInitException {
        IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        if (window == null) {
            window = PlatformUI.getWorkbench().getWorkbenchWindows()[0];
        }
        IWorkbenchPage page = window.getActivePage();
        IEditorPart editor = IDE.openEditor(page, location.file());
        if (editor instanceof ITextEditor text) {
            IDocument document = text.getDocumentProvider().getDocument(text.getEditorInput());
            try {
                if (document != null) {
                    text.selectAndReveal(document.getLineOffset(Math.min(location.line(), document.getNumberOfLines() - 1)), 0);
                }
            } catch (BadLocationException e) {
                // Open at the top.
            }
        }
        return editor;
    }

    static void revealLater(Location location) {
        Display display = PlatformUI.getWorkbench().getDisplay();
        display.asyncExec(() -> {
            try {
                reveal(location);
            } catch (PartInitException e) {
                Notifications.warning("Cannot open " + location.file().getFullPath() + ": " + e.getMessage());
            }
        });
    }
}

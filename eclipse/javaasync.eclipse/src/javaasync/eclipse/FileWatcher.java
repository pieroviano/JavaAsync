package javaasync.eclipse;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.lsp4e.LSPEclipseUtils;
import org.eclipse.lsp4e.LanguageServerWrapper;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;

/**
 * Tells the server about changed {@code .jasync}, {@code .java} and {@code .class} files, as the VS Code extension does
 * with its file system watcher. The server does not register for {@code workspace/didChangeWatchedFiles}, so LSP4E
 * would never send it; without it the diagnostics do not notice a Java class that appears.
 */
public final class FileWatcher implements IResourceChangeListener {

    private static final Set<String> EXTENSIONS = Set.of("jasync", "java", "class");
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private FileWatcher() {
    }

    /** Starts watching the workspace; safe to call many times. */
    static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            ResourcesPlugin.getWorkspace().addResourceChangeListener(new FileWatcher(), IResourceChangeEvent.POST_CHANGE);
        }
    }

    @Override
    public void resourceChanged(IResourceChangeEvent event) {
        IResourceDelta delta = event.getDelta();
        if (delta == null) {
            return;
        }
        List<FileEvent> events = new ArrayList<>();
        try {
            delta.accept(d -> {
                IResource resource = d.getResource();
                if (resource.getType() != IResource.FILE) {
                    return true;
                }
                String extension = resource.getFileExtension();
                if (extension == null || !EXTENSIONS.contains(extension)) {
                    return false;
                }
                FileChangeType type = switch (d.getKind()) {
                    case IResourceDelta.ADDED -> FileChangeType.Created;
                    case IResourceDelta.REMOVED -> FileChangeType.Deleted;
                    default -> (d.getFlags() & (IResourceDelta.CONTENT | IResourceDelta.REPLACED)) != 0
                            ? FileChangeType.Changed : null;
                };
                URI uri = LSPEclipseUtils.toUri(resource);
                if (type != null && uri != null) {
                    events.add(new FileEvent(uri.toString(), type));
                }
                return false;
            });
        } catch (CoreException e) {
            JavaAsyncConsole.log("Could not read the changed files: " + e);
            return;
        }
        if (events.isEmpty()) {
            return;
        }
        DidChangeWatchedFilesParams params = new DidChangeWatchedFilesParams(events);
        for (LanguageServerWrapper wrapper : ServerControl.wrappers()) {
            if (wrapper.isActive()) {
                wrapper.sendNotification(server -> server.getWorkspaceService().didChangeWatchedFiles(params));
            }
        }
    }
}

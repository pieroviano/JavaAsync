package javaasync.eclipse;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;

/**
 * The generated Java files in the workspace. The language server writes them on save, behind Eclipse's back; this class
 * refreshes the generated folders, so that JDT sees and builds the files, and marks them derived, so that Eclipse warns
 * before they are edited and team providers ignore them.
 */
public final class GeneratedFiles {

    /** The first lines of a generated file: {@code // @javaasync-generated source=Name.jasync}. */
    private static final Pattern MARKER = Pattern.compile("@javaasync-generated\\s+source=(\\S+)");

    private static final String[] ROOTS = {
            "target/" + ProjectLayout.MAIN_GENERATED, "target/" + ProjectLayout.TEST_GENERATED,
            "build/" + ProjectLayout.MAIN_GENERATED, "build/" + ProjectLayout.TEST_GENERATED };

    /** Milliseconds between the rounds of refreshing after a save: the server needs a moment, the first time seconds. */
    static final long[] DELAYS = { 400, 800, 1500, 3000, 5000 };

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final Map<IProject, RefreshJob> JOBS = new HashMap<>();
    private static final List<Consumer<IFile>> SHOW_LISTENERS = new CopyOnWriteArrayList<>();

    private GeneratedFiles() {
    }

    // --- the header ---------------------------------------------------------------------------------------------

    /** The name of the {@code .jasync} file that a generated Java file came from, from its first lines; null if it is not generated. */
    public static String sourceName(IFile file) {
        if (!"java".equals(file.getFileExtension()) || !file.exists()) {
            return null;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.getContents(true), StandardCharsets.UTF_8))) {
            for (int i = 0; i < 5; i++) {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                Matcher m = MARKER.matcher(line);
                if (m.find()) {
                    return m.group(1);
                }
            }
        } catch (java.io.IOException | CoreException e) {
            // Not readable: not shown as generated.
        }
        return null;
    }

    /** True if the path is below a folder where JavaAsync writes Java ({@code generated-sources/javaasync} and the test one). */
    public static boolean isInGeneratedFolder(IPath projectRelative) {
        String text = projectRelative.toString();
        return text.contains(ProjectLayout.MAIN_GENERATED + "/") || text.contains(ProjectLayout.TEST_GENERATED + "/");
    }

    // --- a generated file shown on purpose -----------------------------------------------------------------------

    /**
     * Calls the listener before a generated file is opened on purpose (Show Generated Java), so that a feature that opens
     * the source instead of generated files can leave this one alone.
     */
    public static void addShowListener(Consumer<IFile> listener) {
        SHOW_LISTENERS.add(listener);
    }

    static void fireShown(IFile file) {
        SHOW_LISTENERS.forEach(l -> l.accept(file));
    }

    // --- refresh and derived ----------------------------------------------------------------------------------------

    /** Watches the workspace: a saved {@code .jasync} file means that the generated Java changes soon. Safe to call many times. */
    static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            ResourcesPlugin.getWorkspace().addResourceChangeListener(new Watcher(), IResourceChangeEvent.POST_CHANGE);
        }
    }

    /** The generated folders of a project that exist on disk, as project relative paths (conventional ones and class path entries). */
    static List<IPath> roots(IProject project) {
        List<IPath> result = new ArrayList<>();
        for (String root : ROOTS) {
            result.add(new Path(root));
        }
        try {
            if (project.isOpen() && project.hasNature(org.eclipse.jdt.core.JavaCore.NATURE_ID)) {
                for (var entry : org.eclipse.jdt.core.JavaCore.create(project).getRawClasspath()) {
                    if (GeneratedFolders.isGenerated(entry) && entry.getPath().segmentCount() > 1) {
                        IPath relative = entry.getPath().removeFirstSegments(1);
                        if (!result.contains(relative)) {
                            result.add(relative);
                        }
                    }
                }
            }
        } catch (CoreException e) {
            // Only the conventional folders then.
        }
        return result;
    }

    /**
     * Refreshes the generated folders of the project and marks everything in them derived. A folder that is not known to
     * Eclipse yet (the first generation) is found by refreshing its nearest known ancestor.
     *
     * @return true if a file or folder was marked derived
     */
    public static boolean refreshAndMark(IProject project, IProgressMonitor monitor) throws CoreException {
        if (!project.isAccessible() || project.getLocation() == null) {
            return false;
        }
        boolean marked = false;
        for (IPath relative : roots(project)) {
            if (!project.getLocation().append(relative).toFile().isDirectory()) {
                continue;
            }
            // Step down from the project, refreshing one level at a time until the folder is known.
            for (int i = 1; i <= relative.segmentCount(); i++) {
                IFolder step = project.getFolder(relative.uptoSegment(i));
                if (!step.exists()) {
                    step.getParent().refreshLocal(IResource.DEPTH_ONE, monitor);
                }
            }
            IFolder root = project.getFolder(relative);
            if (!root.exists()) {
                continue;
            }
            root.refreshLocal(IResource.DEPTH_INFINITE, monitor);
            marked |= markDerived(root);
        }
        return marked;
    }

    private static boolean markDerived(IFolder root) throws CoreException {
        boolean[] marked = { false };
        root.accept(resource -> {
            if (!resource.isDerived(IResource.NONE)) {
                resource.setDerived(true, null);
                marked[0] = true;
            }
            return true;
        });
        return marked[0];
    }

    /** Refreshes (and marks) now, then once more after each delay of {@link #DELAYS}: the server may still be writing. */
    public static synchronized void refreshSoon(IProject project) {
        JOBS.computeIfAbsent(project, RefreshJob::new).restart();
    }

    private static final class RefreshJob extends Job {
        private final IProject project;
        private int round;

        RefreshJob(IProject project) {
            super("Refresh the Java generated by JavaAsync in " + project.getName());
            this.project = project;
            setSystem(true);
        }

        synchronized void restart() {
            round = 0;
            schedule(DELAYS[0]);
        }

        @Override
        protected IStatus run(IProgressMonitor monitor) {
            synchronized (this) {
                round++;
            }
            try {
                refreshAndMark(project, monitor);
            } catch (CoreException e) {
                return new Status(IStatus.WARNING, BundledServer.BUNDLE_ID, "Cannot refresh the generated Java: " + e.getMessage(), e);
            }
            synchronized (this) {
                if (round < DELAYS.length) {
                    schedule(DELAYS[round]);
                }
            }
            return Status.OK_STATUS;
        }
    }

    /** A saved or changed .jasync file starts the refresh; a new file in a generated folder is marked derived. */
    private static final class Watcher implements IResourceChangeListener {
        @Override
        public void resourceChanged(IResourceChangeEvent event) {
            IResourceDelta delta = event.getDelta();
            if (delta == null) {
                return;
            }
            Set<IProject> projects = new java.util.LinkedHashSet<>();
            try {
                delta.accept(d -> {
                    IResource resource = d.getResource();
                    if (resource.getType() != IResource.FILE) {
                        return true;
                    }
                    String extension = resource.getFileExtension();
                    if ("jasync".equals(extension)) {
                        int flags = d.getFlags();
                        if (d.getKind() != IResourceDelta.CHANGED || (flags & (IResourceDelta.CONTENT | IResourceDelta.REPLACED)) != 0) {
                            projects.add(resource.getProject());
                        }
                    } else if (d.getKind() == IResourceDelta.ADDED && isInGeneratedFolder(resource.getProjectRelativePath())
                            && !resource.isDerived(IResource.NONE)) {
                        projects.add(resource.getProject());
                    }
                    return false;
                });
            } catch (CoreException e) {
                JavaAsyncConsole.log("Could not read the changed files: " + e);
                return;
            }
            projects.forEach(GeneratedFiles::refreshSoon);
        }
    }
}

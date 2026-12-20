package javaasync.eclipse;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.core.ElementChangedEvent;
import org.eclipse.jdt.core.IElementChangedListener;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaElementDelta;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.lsp4e.LanguageServerWrapper;

/**
 * Tells the language server which projects there are and what their layout is ({@code javaasync/configure}), as
 * {@code projects.ts} does in VS Code: when a server has started, and again when the class path of a project changes, a
 * project is opened, closed, added or removed, or the first {@code .jasync} file of a project appears.
 *
 * <p>The same pass puts the generated folders right ({@link GeneratedFolders}) and updates the warnings on the build
 * files ({@link ProjectChecks}), because all of them follow the same events.
 */
public final class ProjectSync {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final SyncJob JOB = new SyncJob();
    /** The process that each wrapper had when it got its configuration: a restarted server has a new one. */
    private static final Map<LanguageServerWrapper, Long> CONFIGURED = new WeakHashMap<>();

    /** The last configuration sent, for tests. */
    private static volatile List<JavaAsyncApi.ProjectConfig> lastSent = List.of();

    private ProjectSync() {
    }

    /** Starts listening; safe to call many times. */
    static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            JavaCore.addElementChangedListener(new ClasspathListener(), ElementChangedEvent.POST_CHANGE);
            ResourcesPlugin.getWorkspace().addResourceChangeListener(new ProjectListener(), IResourceChangeEvent.POST_CHANGE);
        }
    }

    /** Call when a server process is starting: its configuration is sent as soon as it is connected. */
    static void serverStarting() {
        install();
        JOB.again(0, true);
    }

    /** The projects that the last pass sent, for tests. */
    public static List<JavaAsyncApi.ProjectConfig> lastSent() {
        return lastSent;
    }

    /** Runs a pass now, on the calling thread (a test, or a command). */
    public static void syncNow(IProgressMonitor monitor) {
        JOB.pass(monitor, false);
    }

    static void schedule(long delayMillis) {
        JOB.again(delayMillis, false);
    }

    private static final class SyncJob extends Job {

        private static final int MAX_ATTEMPTS = 240;

        /** A server process is starting: its configuration goes out when it is connected. */
        private volatile boolean starting;
        private volatile int attempts;

        SyncJob() {
            super("Configure the JavaAsync language server");
            setSystem(true);
        }

        void again(long delay, boolean serverStarting) {
            if (serverStarting) {
                starting = true;
                attempts = 0;
            }
            schedule(delay);
        }

        @Override
        protected IStatus run(IProgressMonitor monitor) {
            boolean onlyNew = starting;
            boolean pending = pass(monitor, onlyNew);
            if (onlyNew) {
                if (pending && ++attempts < MAX_ATTEMPTS) {
                    schedule(500);
                } else {
                    starting = false;
                }
            }
            return Status.OK_STATUS;
        }

        /**
         * One pass: the class path of the generated folders, the warnings, and the configuration for each connected server.
         *
         * @param onlyNewProcesses send only to servers whose process has no configuration yet (a server is starting)
         * @return true if a server is not connected yet, or still the old process, so the pass should run again
         */
        boolean pass(IProgressMonitor monitor, boolean onlyNewProcesses) {
            List<IJavaProject> projects = ProjectLayout.jasyncProjects();
            for (IJavaProject project : projects) {
                try {
                    GeneratedFolders.ensure(project);
                    ProjectChecks.update(project, BundledServer.version());
                } catch (CoreException | RuntimeException e) {
                    JavaAsyncConsole.log("Could not set up " + project.getElementName() + ": " + e);
                }
            }
            List<LanguageServerWrapper> wrappers = ServerControl.wrappers();
            List<JavaAsyncApi.ProjectConfig> configs = new ArrayList<>();
            for (IJavaProject project : projects) {
                try {
                    configs.add(ProjectLayout.layout(project));
                } catch (CoreException | RuntimeException e) {
                    JavaAsyncConsole.log("No layout for " + project.getElementName() + ": " + e);
                }
            }
            lastSent = List.copyOf(configs);
            boolean pending = false;
            boolean sent = false;
            for (LanguageServerWrapper wrapper : wrappers) {
                ProcessHandle process = wrapper.getProcessHandle();
                long pid = process == null ? 0L : process.pid();
                if (!wrapper.isActive() || process == null) {
                    pending = true;
                    continue;
                }
                synchronized (CONFIGURED) {
                    if (onlyNewProcesses && Long.valueOf(pid).equals(CONFIGURED.get(wrapper))) {
                        pending = true;
                        continue;
                    }
                    CONFIGURED.put(wrapper, pid);
                }
                if (configs.isEmpty()) {
                    continue;
                }
                JavaAsyncApi.ConfigureParams params = new JavaAsyncApi.ConfigureParams(configs);
                try {
                    wrapper.sendNotification(server -> ((JavaAsyncApi) server).configure(params));
                    sent = true;
                } catch (RuntimeException e) {
                    JavaAsyncConsole.log("Could not configure the projects: " + e);
                }
            }
            if (sent) {
                JavaAsyncConsole.log("Configuring " + configs.size() + " project(s): " + describe(configs));
            }
            return pending;
        }
    }

    /**
     * Sends the layout of these projects to the running servers now, on the calling thread. The server gives a document that
     * belongs to no configured project a project of its own (its directory) and never moves it, so a new project must be
     * known to the server before its first document is opened: this runs when the project or its first {@code .jasync}
     * file appears, not after the delay of a normal pass.
     */
    static void configureNow(java.util.Collection<IProject> projects) {
        List<LanguageServerWrapper> wrappers = ServerControl.wrappers();
        if (wrappers.isEmpty()) {
            return;
        }
        List<JavaAsyncApi.ProjectConfig> configs = new ArrayList<>();
        for (IProject project : projects) {
            try {
                if (project.isOpen() && project.hasNature(JavaCore.NATURE_ID)) {
                    configs.add(ProjectLayout.layout(JavaCore.create(project)));
                }
            } catch (CoreException | RuntimeException e) {
                JavaAsyncConsole.log("No layout for " + project.getName() + " yet: " + e);
            }
        }
        if (configs.isEmpty()) {
            return;
        }
        JavaAsyncApi.ConfigureParams params = new JavaAsyncApi.ConfigureParams(configs);
        for (LanguageServerWrapper wrapper : wrappers) {
            if (wrapper.isActive()) {
                wrapper.sendNotification(server -> ((JavaAsyncApi) server).configure(params));
            }
        }
        JavaAsyncConsole.log("Configuring " + configs.size() + " new project(s): " + describe(configs));
    }

    private static String describe(List<JavaAsyncApi.ProjectConfig> configs) {
        StringBuilder text = new StringBuilder();
        for (JavaAsyncApi.ProjectConfig config : configs) {
            if (text.length() > 0) {
                text.append(", ");
            }
            text.append(config.root).append(" (").append(config.classPath == null ? 0 : config.classPath.size())
                    .append(" class path entries, release ").append(config.release).append(')');
        }
        return text.toString();
    }

    /** A class path that changed, a project that was opened or closed: configure again, after things settle. */
    private static final class ClasspathListener implements IElementChangedListener {
        @Override
        public void elementChanged(ElementChangedEvent event) {
            if (affected(event.getDelta())) {
                schedule(1000);
            }
        }

        private static boolean affected(IJavaElementDelta delta) {
            IJavaElement element = delta.getElement();
            if (element instanceof IJavaProject) {
                int flags = delta.getFlags();
                return delta.getKind() != IJavaElementDelta.CHANGED
                        || (flags & (IJavaElementDelta.F_CLASSPATH_CHANGED | IJavaElementDelta.F_RESOLVED_CLASSPATH_CHANGED
                        | IJavaElementDelta.F_OPENED | IJavaElementDelta.F_CLOSED)) != 0;
            }
            for (IJavaElementDelta child : delta.getAffectedChildren()) {
                if (child.getElement() instanceof IJavaProject && affected(child)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** A new project, or the first or last {@code .jasync} file of one, or a changed build file. */
    private static final class ProjectListener implements IResourceChangeListener {
        @Override
        public void resourceChanged(IResourceChangeEvent event) {
            IResourceDelta delta = event.getDelta();
            if (delta == null) {
                return;
            }
            boolean[] affected = { false };
            Set<IProject> added = new LinkedHashSet<>();
            try {
                delta.accept(d -> {
                    IResource resource = d.getResource();
                    if (resource.getType() == IResource.PROJECT) {
                        if (d.getKind() != IResourceDelta.CHANGED || (d.getFlags() & IResourceDelta.OPEN) != 0) {
                            added.add((IProject) resource);
                            affected[0] = true;
                        }
                        return true;
                    }
                    if (resource.getType() == IResource.FILE) {
                        String name = resource.getName();
                        boolean build = resource.getParent() instanceof IProject
                                && (name.equals("pom.xml") || name.startsWith("build.gradle"));
                        boolean changed = "jasync".equals(resource.getFileExtension()) && d.getKind() != IResourceDelta.CHANGED;
                        if (changed && d.getKind() == IResourceDelta.ADDED) {
                            added.add(resource.getProject());
                        }
                        if (build || changed) {
                            affected[0] = true;
                        }
                        return false;
                    }
                    return true;
                });
            } catch (CoreException e) {
                return;
            }
            if (!added.isEmpty()) {
                configureNow(added);
            }
            if (affected[0]) {
                schedule(1000);
            }
        }
    }
}

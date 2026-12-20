package javaasync.eclipse;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.core.resources.ICommand;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.IResourceVisitor;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.resources.WorkspaceJob;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.jdt.core.JavaCore;

/**
 * Adds the {@link SmapBuilder} to the Java projects that have {@code .jasync} files: at startup, when a project opens
 * and when a {@code .jasync} file appears. The builder goes to the end of the build spec, after the Java builder.
 */
public final class SmapBuilderInstaller implements IResourceChangeListener {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** Starts watching the workspace and looks at the projects that exist; safe to call many times. */
    public static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            ResourcesPlugin.getWorkspace().addResourceChangeListener(new SmapBuilderInstaller(),
                    IResourceChangeEvent.POST_CHANGE);
            schedule(List.of(ResourcesPlugin.getWorkspace().getRoot().getProjects()));
        }
    }

    @Override
    public void resourceChanged(IResourceChangeEvent event) {
        IResourceDelta delta = event.getDelta();
        if (delta == null) {
            return;
        }
        Set<IProject> candidates = new HashSet<>();
        try {
            delta.accept(d -> {
                IResource resource = d.getResource();
                if (resource.getType() == IResource.ROOT) {
                    return true;
                }
                if (resource.getType() == IResource.PROJECT) {
                    boolean opened = d.getKind() == IResourceDelta.ADDED || (d.getFlags() & IResourceDelta.OPEN) != 0;
                    if (opened) {
                        candidates.add((IProject) resource);
                    }
                    return true;
                }
                if (resource.getType() == IResource.FILE && d.getKind() == IResourceDelta.ADDED
                        && "jasync".equals(resource.getFileExtension())) {
                    candidates.add(resource.getProject());
                }
                return true;
            });
        } catch (CoreException e) {
            return;
        }
        schedule(new ArrayList<>(candidates));
    }

    private static void schedule(List<IProject> projects) {
        if (projects.isEmpty()) {
            return;
        }
        WorkspaceJob job = new WorkspaceJob("JavaAsync: build order") {
            @Override
            public IStatus runInWorkspace(IProgressMonitor monitor) {
                for (IProject project : projects) {
                    try {
                        if (applies(project)) {
                            add(project);
                        }
                    } catch (CoreException e) {
                        JavaAsyncConsole.log("Could not add the SMAP builder to " + project.getName() + ": " + e.getMessage());
                    }
                }
                return Status.OK_STATUS;
            }
        };
        job.setSystem(true);
        job.setRule(ResourcesPlugin.getWorkspace().getRoot());
        job.schedule();
    }

    private static boolean applies(IProject project) throws CoreException {
        if (!project.isAccessible() || !project.hasNature(JavaCore.NATURE_ID) || hasBuilder(project)) {
            return false;
        }
        boolean[] found = { false };
        project.accept((IResourceVisitor) resource -> {
            if (found[0]) {
                return false;
            }
            if (resource.getType() == IResource.FILE && "jasync".equals(resource.getFileExtension())) {
                found[0] = true;
            }
            return !found[0];
        });
        return found[0];
    }

    /** True if the project's build spec has the builder. */
    public static boolean hasBuilder(IProject project) throws CoreException {
        for (ICommand command : project.getDescription().getBuildSpec()) {
            if (SmapBuilder.ID.equals(command.getBuilderName())) {
                return true;
            }
        }
        return false;
    }

    /** Appends the builder to the build spec, so that it runs after the Java builder; does nothing if it is there. */
    public static void add(IProject project) throws CoreException {
        if (hasBuilder(project)) {
            return;
        }
        IProjectDescription description = project.getDescription();
        ICommand[] old = description.getBuildSpec();
        ICommand[] spec = new ICommand[old.length + 1];
        System.arraycopy(old, 0, spec, 0, old.length);
        ICommand command = description.newCommand();
        command.setBuilderName(SmapBuilder.ID);
        spec[old.length] = command;
        description.setBuildSpec(spec);
        project.setDescription(description, null);
    }
}

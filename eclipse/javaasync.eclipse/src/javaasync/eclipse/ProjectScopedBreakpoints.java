package javaasync.eclipse;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.dom.Message;
import org.eclipse.jdt.debug.core.IJavaBreakpoint;
import org.eclipse.jdt.debug.core.IJavaBreakpointListener;
import org.eclipse.jdt.debug.core.IJavaDebugTarget;
import org.eclipse.jdt.debug.core.IJavaLineBreakpoint;
import org.eclipse.jdt.debug.core.IJavaStratumLineBreakpoint;
import org.eclipse.jdt.debug.core.IJavaThread;
import org.eclipse.jdt.debug.core.IJavaType;
import org.eclipse.jdt.debug.core.JDIDebugModel;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

/**
 * A stratum breakpoint matches classes by name and source path, not by project. Two projects with the same class and
 * the same relative {@code .jasync} path would each stop in the other's run. This installs a breakpoint of a
 * {@code .jasync} file only in a launch whose project has the breakpoint's project on its class path (itself, or a
 * project it requires, however indirectly). Launches without a project (remote debugging) get every breakpoint.
 */
public final class ProjectScopedBreakpoints implements IJavaBreakpointListener {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private ProjectScopedBreakpoints() {
    }

    /** Safe to call many times. */
    public static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            JDIDebugModel.addJavaBreakpointListener(new ProjectScopedBreakpoints());
        }
    }

    @Override
    public int installingBreakpoint(IJavaDebugTarget target, IJavaBreakpoint breakpoint, IJavaType type) {
        try {
            if (breakpoint instanceof IJavaStratumLineBreakpoint stratum
                    && JasyncBreakpoints.STRATUM.equals(stratum.getStratum())
                    && !isOnClassPathOf(target.getLaunch(), stratum.getMarker().getResource())) {
                return DONT_INSTALL;
            }
        } catch (CoreException | RuntimeException e) {
            // Unknown: install.
        }
        return DONT_CARE;
    }

    private static boolean isOnClassPathOf(ILaunch launch, IResource resource) throws CoreException {
        if (launch == null || launch.getLaunchConfiguration() == null || resource == null) {
            return true;
        }
        String name = launch.getLaunchConfiguration().getAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, "");
        IProject launched = name.isEmpty() ? null : ResourcesPlugin.getWorkspace().getRoot().getProject(name);
        if (launched == null || !launched.isAccessible()) {
            return true;
        }
        Set<String> projects = new HashSet<>();
        collect(launched, projects);
        return projects.contains(resource.getProject().getName());
    }

    private static void collect(IProject project, Set<String> into) throws CoreException {
        if (!into.add(project.getName()) || !project.isAccessible() || !project.hasNature(JavaCore.NATURE_ID)) {
            return;
        }
        IJavaProject java = JavaCore.create(project);
        for (String required : java.getRequiredProjectNames()) {
            collect(ResourcesPlugin.getWorkspace().getRoot().getProject(required), into);
        }
    }

    @Override
    public void addingBreakpoint(IJavaDebugTarget target, IJavaBreakpoint breakpoint) {
    }

    @Override
    public void breakpointInstalled(IJavaDebugTarget target, IJavaBreakpoint breakpoint) {
    }

    @Override
    public int breakpointHit(IJavaThread thread, IJavaBreakpoint breakpoint) {
        return DONT_CARE;
    }

    @Override
    public void breakpointRemoved(IJavaDebugTarget target, IJavaBreakpoint breakpoint) {
    }

    @Override
    public void breakpointHasRuntimeException(IJavaLineBreakpoint breakpoint, DebugException exception) {
    }

    @Override
    public void breakpointHasCompilationErrors(IJavaLineBreakpoint breakpoint, Message[] errors) {
    }
}

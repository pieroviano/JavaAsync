package javaasync.eclipse;

import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchListener;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

/**
 * A launch must not start on class files that the Java builder wrote and the {@link SmapBuilder} has not seen yet. The
 * launch's own build runs before the program starts; this also waits for an automatic build that is still running or
 * queued, for at most a minute.
 */
public final class LaunchBuildWait implements ILaunchListener {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final long LIMIT_MILLIS = 60_000;

    private LaunchBuildWait() {
    }

    public static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            DebugPlugin.getDefault().getLaunchManager().addLaunchListener(new LaunchBuildWait());
        }
    }

    @Override
    public void launchAdded(ILaunch launch) {
        try {
            if (launch.getLaunchConfiguration() == null || !ILaunchManager.DEBUG_MODE.equals(launch.getLaunchMode())) {
                return;
            }
            String name = launch.getLaunchConfiguration().getAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, "");
            IProject project = name.isEmpty() ? null : ResourcesPlugin.getWorkspace().getRoot().getProject(name);
            if (project == null || !project.isAccessible() || !SmapBuilderInstaller.hasBuilder(project)) {
                return;
            }
            long end = System.currentTimeMillis() + LIMIT_MILLIS;
            IProgressMonitor monitor = new NullProgressMonitor() {
                @Override
                public boolean isCanceled() {
                    return System.currentTimeMillis() > end;
                }
            };
            Job.getJobManager().join(ResourcesPlugin.FAMILY_AUTO_BUILD, monitor);
        } catch (OperationCanceledException e) {
            JavaAsyncConsole.log("Debug: a build was still running after a minute; the program starts anyway.");
        } catch (Exception e) {
            // Not a Java launch, or interrupted: nothing to wait for.
        }
    }

    @Override
    public void launchRemoved(ILaunch launch) {
    }

    @Override
    public void launchChanged(ILaunch launch) {
    }
}

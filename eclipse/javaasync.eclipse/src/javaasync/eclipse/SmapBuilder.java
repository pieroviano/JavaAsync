package javaasync.eclipse;

import java.util.Map;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;

/**
 * Runs after the Java builder and writes the line map of the {@code .jasync} sources into the class files that the
 * Java builder just wrote (see {@link SmapInjection}). It is idempotent: classes that have the map are not touched.
 * {@link SmapBuilderInstaller} adds it to the projects that have {@code .jasync} files.
 */
public class SmapBuilder extends IncrementalProjectBuilder {

    public static final String ID = "javaasync.eclipse.smapBuilder";

    @Override
    protected IProject[] build(int kind, Map<String, String> args, IProgressMonitor monitor) throws CoreException {
        if (kind == CLEAN_BUILD || !Preferences.getBoolean(Preferences.INJECT_BEFORE_LAUNCH)) {
            return null;
        }
        IProject project = getProject();
        try {
            int changed = SmapInjection.inject(project);
            if (changed > 0) {
                JavaAsyncConsole.log("Debug: SMAP written into " + changed + " class file(s) of " + project.getName());
            }
        } catch (Exception e) {
            // A failed injection must not fail the build: breakpoints in .jasync files do not bind, nothing else.
            JavaAsyncConsole.log("Debug: the SMAP of " + project.getName() + " could not be written: " + e);
        }
        return null;
    }
}

package javaasync.eclipse;

import org.eclipse.ui.IStartup;

/** Starts the debugging support when the workbench starts: the builder installer, the stop opener, the launch wait and the project scope of breakpoints. */
public final class DebugStartup implements IStartup {

    @Override
    public void earlyStartup() {
        install();
    }

    /** Safe to call many times. */
    public static void install() {
        SmapBuilderInstaller.install();
        StoppedInGeneratedSource.install();
        LaunchBuildWait.install();
        ProjectScopedBreakpoints.install();
    }
}

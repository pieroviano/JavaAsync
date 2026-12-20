package javaasync.eclipse;

import org.eclipse.ui.IStartup;

/** Starts the parts of the plugin that watch the workspace, so that they work before a {@code .jasync} file is opened. */
public class Startup implements IStartup {

    @Override
    public void earlyStartup() {
        install();
    }

    /** Safe to call many times. */
    public static void install() {
        ProjectSync.install();
        GeneratedFiles.install();
        GeneratedEditors.install();
    }
}

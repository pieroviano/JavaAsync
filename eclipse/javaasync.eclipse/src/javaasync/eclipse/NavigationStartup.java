package javaasync.eclipse;

import org.eclipse.ui.IStartup;

/** Installs the redirect of generated files once the workbench is up. */
public class NavigationStartup implements IStartup {

    @Override
    public void earlyStartup() {
        GeneratedRedirect.install();
    }
}

package javaasync.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;

/** The command "Restart Language Server". */
public class RestartServerHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) {
        // LSP4E can block while a server starts, so not on the UI thread.
        new Job("Restart the JavaAsync language server") {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                ServerControl.restart();
                return Status.OK_STATUS;
            }
        }.schedule();
        return null;
    }
}

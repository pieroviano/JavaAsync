package javaasync.eclipse;

import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.texteditor.ITextEditor;

/** What the handlers of Show Generated Java and Open Source share. */
final class CommandSupport {

    /** The file of the active editor and its cursor line (0-based); the editor is saved first when it has changes. */
    record Active(IFile file, int line) {
    }

    interface Task {
        void run(IProgressMonitor monitor) throws Exception;
    }

    private CommandSupport() {
    }

    /** Call on the UI thread. Null if the active editor shows no workspace file. */
    static Active active(ExecutionEvent event, boolean save) {
        IEditorPart editor = HandlerUtil.getActiveEditor(event);
        if (editor == null) {
            return null;
        }
        IEditorInput input = editor.getEditorInput();
        if (!(input instanceof IFileEditorInput fileInput)) {
            return null;
        }
        if (save && editor.isDirty()) {
            editor.doSave(null);
        }
        int line = 0;
        if (editor instanceof ITextEditor text && text.getSelectionProvider().getSelection() instanceof ITextSelection selection) {
            line = selection.getStartLine();
        }
        return new Active(fileInput.getFile(), line);
    }

    /** Runs the work in a job and shows what goes wrong as a warning. */
    static void background(String name, Task task) {
        new Job(name) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    task.run(monitor);
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null && e instanceof java.util.concurrent.ExecutionException ? e.getCause() : e;
                    Notifications.warning(cause instanceof IllegalStateException ? cause.getMessage()
                            : name + " failed: " + cause);
                }
                return Status.OK_STATUS;
            }
        }.schedule();
    }
}

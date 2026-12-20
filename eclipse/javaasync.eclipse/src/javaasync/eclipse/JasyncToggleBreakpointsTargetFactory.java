package javaasync.eclipse;

import java.io.IOException;
import java.util.Set;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IAdaptable;
import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.ui.actions.IToggleBreakpointsTarget;
import org.eclipse.debug.ui.actions.IToggleBreakpointsTargetFactory;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.IWorkbenchPart;

/** Toggle Breakpoint (Ctrl+Shift+B, the ruler) in the editor of a {@code .jasync} file sets a stratum breakpoint. */
public class JasyncToggleBreakpointsTargetFactory implements IToggleBreakpointsTargetFactory {

    public static final String ID = "javaasync.eclipse.toggleBreakpoint";

    private final IToggleBreakpointsTarget target = new JasyncToggleTarget();

    @Override
    public Set<String> getToggleTargets(IWorkbenchPart part, ISelection selection) {
        return fileOf(part) != null ? Set.of(ID) : Set.of();
    }

    @Override
    public String getDefaultToggleTarget(IWorkbenchPart part, ISelection selection) {
        return fileOf(part) != null ? ID : null;
    }

    @Override
    public IToggleBreakpointsTarget createToggleTarget(String targetID) {
        return ID.equals(targetID) ? target : null;
    }

    @Override
    public String getToggleTargetName(String targetID) {
        return "JavaAsync Line Breakpoints";
    }

    @Override
    public String getToggleTargetDescription(String targetID) {
        return "Creates a breakpoint on a line of a .jasync file";
    }

    static IFile fileOf(IWorkbenchPart part) {
        if (part instanceof IEditorPart editor) {
            IEditorInput input = editor.getEditorInput();
            if (input instanceof IFileEditorInput fileInput && JasyncBreakpoints.isJasync(fileInput.getFile())) {
                return fileInput.getFile();
            }
            if (input instanceof IAdaptable adaptable && adaptable.getAdapter(IFile.class) instanceof IFile file
                    && JasyncBreakpoints.isJasync(file)) {
                return file;
            }
        }
        return null;
    }

    private static final class JasyncToggleTarget implements IToggleBreakpointsTarget {

        @Override
        public void toggleLineBreakpoints(IWorkbenchPart part, ISelection selection) throws CoreException {
            IFile file = fileOf(part);
            if (file == null || !(selection instanceof ITextSelection text)) {
                return;
            }
            try {
                JasyncBreakpoints.toggle(file, text.getStartLine() + 1);
            } catch (IOException e) {
                throw new DebugException(new org.eclipse.core.runtime.Status(org.eclipse.core.runtime.IStatus.ERROR,
                        BundledServer.BUNDLE_ID, e.getMessage(), e));
            }
        }

        @Override
        public boolean canToggleLineBreakpoints(IWorkbenchPart part, ISelection selection) {
            return fileOf(part) != null && selection instanceof ITextSelection;
        }

        @Override
        public void toggleMethodBreakpoints(IWorkbenchPart part, ISelection selection) {
        }

        @Override
        public boolean canToggleMethodBreakpoints(IWorkbenchPart part, ISelection selection) {
            return false;
        }

        @Override
        public void toggleWatchpoints(IWorkbenchPart part, ISelection selection) {
        }

        @Override
        public boolean canToggleWatchpoints(IWorkbenchPart part, ISelection selection) {
            return false;
        }
    }
}

package javaasync.eclipse;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.Position;
import org.eclipse.jface.text.source.Annotation;
import org.eclipse.jface.text.source.IAnnotationModel;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.IPartListener2;
import org.eclipse.ui.IPageListener;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.IWindowListener;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.AbstractTextEditor;
import org.eclipse.ui.texteditor.IEditorStatusLine;

/**
 * The banner of a generated Java file, like the VS Code lens "Generated from Name.jasync: do not edit": the editor is read
 * only, the first line carries an information annotation with the same text, and the status line says it while the editor
 * is active. The command Open Source (context menu) goes to the {@code .jasync} file.
 */
public final class GeneratedEditors implements IPartListener2, IPageListener, IWindowListener {

    /** The annotation type of the banner: the platform's information type. */
    public static final String ANNOTATION_TYPE = "org.eclipse.ui.workbench.texteditor.info";

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** A banner annotation, so that it can be found again. */
    public static final class Banner extends Annotation {
        Banner(String text) {
            super(ANNOTATION_TYPE, false, text);
        }
    }

    private GeneratedEditors() {
    }

    /** Decorates the open editors and every editor that opens later; safe to call many times, on any thread. */
    static void install() {
        if (!PlatformUI.isWorkbenchRunning() || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        IWorkbench workbench = PlatformUI.getWorkbench();
        GeneratedEditors listener = new GeneratedEditors();
        workbench.getDisplay().asyncExec(() -> {
            workbench.addWindowListener(listener);
            for (IWorkbenchWindow window : workbench.getWorkbenchWindows()) {
                listener.windowOpened(window);
            }
        });
    }

    public static String bannerText(String source) {
        return "Generated from " + source + ": do not edit. Open the source with JavaAsync > Open Source";
    }

    // --- listeners ----------------------------------------------------------------------------------------------

    @Override
    public void windowOpened(IWorkbenchWindow window) {
        window.addPageListener(this);
        for (IWorkbenchPage page : window.getPages()) {
            pageOpened(page);
        }
    }

    @Override
    public void pageOpened(IWorkbenchPage page) {
        page.addPartListener(this);
        for (var reference : page.getEditorReferences()) {
            decorate(reference.getEditor(false));
        }
    }

    @Override
    public void partOpened(IWorkbenchPartReference reference) {
        decorate(reference.getPart(false));
    }

    @Override
    public void partInputChanged(IWorkbenchPartReference reference) {
        decorate(reference.getPart(false));
    }

    @Override
    public void partActivated(IWorkbenchPartReference reference) {
        if (reference.getPart(false) instanceof IEditorPart editor && editor.getEditorInput() instanceof IFileEditorInput input) {
            // The status line belongs to the active editor.
            String source = GeneratedFiles.sourceName(input.getFile());
            if (source != null) {
                status(editor, bannerText(source));
            }
        }
    }

    @Override
    public void windowClosed(IWorkbenchWindow window) {
    }

    @Override
    public void windowActivated(IWorkbenchWindow window) {
    }

    @Override
    public void windowDeactivated(IWorkbenchWindow window) {
    }

    @Override
    public void pageActivated(IWorkbenchPage page) {
    }

    @Override
    public void pageClosed(IWorkbenchPage page) {
    }

    // --- the work -----------------------------------------------------------------------------------------------

    /** Decorates the editor if its file is generated Java: reads the file in a job, then changes the editor on the UI thread. */
    public static void decorate(Object part) {
        if (!(part instanceof IEditorPart editor) || !(editor.getEditorInput() instanceof IFileEditorInput input)) {
            return;
        }
        IFile file = input.getFile();
        if (!"java".equals(file.getFileExtension()) || !GeneratedFiles.isInGeneratedFolder(file.getProjectRelativePath())) {
            return;
        }
        new Job("JavaAsync: check for generated Java") {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                String source = GeneratedFiles.sourceName(file);
                if (source != null) {
                    Display display = PlatformUI.getWorkbench().getDisplay();
                    display.asyncExec(() -> apply(editor, source));
                }
                return Status.OK_STATUS;
            }
        }.schedule();
    }

    /** Makes the editor read only and puts the banner on its first line. Call on the UI thread. */
    static void apply(IEditorPart editor, String source) {
        ISourceViewer viewer = viewer(editor);
        if (viewer == null || viewer.getTextWidget() == null || viewer.getTextWidget().isDisposed()) {
            return;
        }
        StyledText widget = viewer.getTextWidget();
        widget.setEditable(false);
        IAnnotationModel model = viewer.getAnnotationModel();
        IDocument document = viewer.getDocument();
        if (model != null && document != null && !hasBanner(model)) {
            try {
                int length = document.getLineLength(0);
                model.addAnnotation(new Banner(bannerText(source)), new Position(0, Math.max(length, 1)));
            } catch (BadLocationException e) {
                // An empty document has no first line.
            }
        }
        status(editor, bannerText(source));
    }

    private static boolean hasBanner(IAnnotationModel model) {
        var iterator = model.getAnnotationIterator();
        while (iterator.hasNext()) {
            if (iterator.next() instanceof Banner) {
                return true;
            }
        }
        return false;
    }

    private static void status(IEditorPart editor, String text) {
        IEditorStatusLine line = editor.getAdapter(IEditorStatusLine.class);
        if (line != null && editor.getSite().getPage().getActiveEditor() == editor) {
            line.setMessage(false, text, null);
        }
    }

    /** The source viewer of a text editor; {@code getSourceViewer()} is protected, and there is no public way to it. */
    public static ISourceViewer viewer(IEditorPart editor) {
        if (!(editor instanceof AbstractTextEditor)) {
            return null;
        }
        try {
            Method method = AbstractTextEditor.class.getDeclaredMethod("getSourceViewer");
            method.setAccessible(true);
            return (ISourceViewer) method.invoke(editor);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}

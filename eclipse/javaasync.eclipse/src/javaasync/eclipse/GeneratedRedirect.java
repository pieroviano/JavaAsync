package javaasync.eclipse;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.jface.viewers.ISelectionChangedListener;
import org.eclipse.jface.viewers.ISelectionProvider;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.lsp4e.LSPEclipseUtils;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IPartListener2;
import org.eclipse.ui.IWindowListener;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.texteditor.ITextEditor;

/**
 * Replaces an editor on a generated Java file by one on the {@code .jasync} file it comes from, at the mapped line, as
 * {@code navigation.ts} does in VS Code. This covers Open Declaration from Java, the Open Type dialog, the Search view
 * and stack trace links. A generated file that is opened plain (the cursor on the marker comment) stays, so it can
 * still be looked at; so does one that {@link #suppress} names.
 */
public final class GeneratedRedirect implements IPartListener2, IWindowListener {

    /** How long to wait for the selection that Open Declaration sets a moment after the editor opened. */
    static final int SETTLE_MILLIS = 1000;
    /** The target's selection is set again after this, in case the editor reset it while it was starting. */
    static final int RESELECT_MILLIS = 300;
    private static final long SUPPRESS_MILLIS = 5000;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final Map<String, Long> SUPPRESSED = new ConcurrentHashMap<>();
    /** Editors that a check is running for: opening fires partOpened and partActivated. */
    private static final Map<IEditorPart, Boolean> IN_FLIGHT = new java.util.WeakHashMap<>();

    /** Editors opened by Show Generated Java: they stay for as long as they are open, however often they are activated. */
    private static final Map<IEditorPart, Boolean> KEPT = new java.util.WeakHashMap<>();

    private volatile boolean redirecting;

    private GeneratedRedirect() {
    }

    /** Listens to every workbench window; safe to call many times, from any thread. */
    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        Display display = PlatformUI.getWorkbench().getDisplay();
        display.asyncExec(() -> {
            GeneratedRedirect redirect = new GeneratedRedirect();
            PlatformUI.getWorkbench().addWindowListener(redirect);
            for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
                redirect.windowOpened(window);
            }
        });
    }

    /** The generated file was opened on purpose (Show Generated Java): do not replace it by its source for a few seconds. */
    public static void suppress(IFile file) {
        SUPPRESSED.put(file.getFullPath().toString(), System.currentTimeMillis() + SUPPRESS_MILLIS);
    }

    /** Ends {@link #suppress} for the file. */
    public static void unsuppress(IFile file) {
        SUPPRESSED.remove(file.getFullPath().toString());
    }

    static boolean isSuppressed(IFile file) {
        Long until = SUPPRESSED.get(file.getFullPath().toString());
        return until != null && until > System.currentTimeMillis();
    }

    // --- listeners ----------------------------------------------------------------------------------------------

    @Override
    public void windowOpened(IWorkbenchWindow window) {
        window.getPartService().addPartListener(this);
    }

    @Override
    public void windowClosed(IWorkbenchWindow window) {
        window.getPartService().removePartListener(this);
    }

    @Override
    public void windowActivated(IWorkbenchWindow window) {
    }

    @Override
    public void windowDeactivated(IWorkbenchWindow window) {
    }

    @Override
    public void partOpened(IWorkbenchPartReference reference) {
        consider(reference);
    }

    /** An editor that is already open and that Open Declaration brings forward. */
    @Override
    public void partActivated(IWorkbenchPartReference reference) {
        consider(reference);
    }

    private void consider(IWorkbenchPartReference reference) {
        if (redirecting || !Preferences.getBoolean(Preferences.REDIRECT_GENERATED)
                || !(reference.getPart(false) instanceof ITextEditor editor)
                || !(editor.getEditorInput() instanceof IFileEditorInput input)
                || !"java".equals(input.getFile().getFileExtension())) {
            return;
        }
        IFile file = input.getFile();
        synchronized (KEPT) {
            if (isSuppressed(file)) {
                KEPT.put(editor, Boolean.TRUE);
            }
            if (KEPT.containsKey(editor)) {
                return;
            }
        }
        synchronized (IN_FLIGHT) {
            if (IN_FLIGHT.put(editor, Boolean.TRUE) != null) {
                return;
            }
        }
        Job job = Job.create("JavaAsync: generated file check", (IProgressMonitor monitor) -> {
            if (!GeneratedSources.isGenerated(file)) {
                finished(editor);
                return;
            }
            Display.getDefault().asyncExec(() -> whenSelectionSettled(editor, line -> redirect(editor, file, line)));
        });
        job.setSystem(true);
        job.schedule();
    }

    private static void finished(IEditorPart editor) {
        synchronized (IN_FLIGHT) {
            IN_FLIGHT.remove(editor);
        }
    }

    // --- the redirect -------------------------------------------------------------------------------------------

    /** Calls back, on the UI thread, with the cursor line once it is past the start or {@link #SETTLE_MILLIS} have passed. */
    static void whenSelectionSettled(ITextEditor editor, IntConsumer then) {
        ISelectionProvider provider = editor.getSelectionProvider();
        if (provider == null) {
            then.accept(0);
            return;
        }
        if (lineOf(provider.getSelection()) > 0) {
            then.accept(lineOf(provider.getSelection()));
            return;
        }
        AtomicBoolean done = new AtomicBoolean();
        Display display = Display.getCurrent();
        ISelectionChangedListener[] listener = new ISelectionChangedListener[1];
        Runnable finish = () -> {
            if (done.compareAndSet(false, true)) {
                provider.removeSelectionChangedListener(listener[0]);
                then.accept(lineOf(provider.getSelection()));
            }
        };
        listener[0] = event -> {
            if (lineOf(event.getSelection()) > 0) {
                finish.run();
            }
        };
        provider.addSelectionChangedListener(listener[0]);
        display.timerExec(SETTLE_MILLIS, finish);
    }

    private static int lineOf(ISelection selection) {
        return selection instanceof ITextSelection text ? text.getStartLine() : 0;
    }

    private void redirect(ITextEditor editor, IFile generated, int line) {
        if (!NavigationMapping.shouldRedirect(Preferences.getBoolean(Preferences.REDIRECT_GENERATED), true, line,
                isSuppressed(generated))) {
            finished(editor);
            return;
        }
        ITextSelection selection = (ITextSelection) editor.getSelectionProvider().getSelection();
        IDocument generatedDocument = editor.getDocumentProvider().getDocument(editor.getEditorInput());
        String generatedLine = lineText(generatedDocument, line);
        int generatedColumn = selection.getOffset() - lineOffset(generatedDocument, line);
        Job job = Job.create("JavaAsync: open the source of a generated file", (IProgressMonitor monitor) -> {
            try {
                JavaAsyncApi.LineLocation target = GeneratedSources.sourceLocation(generated, line);
                if (target == null || target.uri == null) {
                    finished(editor);
                    return;
                }
                Display.getDefault().asyncExec(() -> open(editor, generated, target, generatedLine, generatedColumn));
            } catch (Exception e) {
                JavaAsyncConsole.log("Redirect of " + generated.getFullPath() + " failed: " + e);
                finished(editor);
            }
        });
        job.setSystem(true);
        job.schedule();
    }

    private void open(ITextEditor generatedEditor, IFile generated, JavaAsyncApi.LineLocation target, String generatedLine,
            int generatedColumn) {
        IFile source = LSPEclipseUtils.getFileHandle(URI.create(target.uri));
        if (source == null || !source.exists()) {
            finished(generatedEditor);
            return;
        }
        IWorkbenchPage page = generatedEditor.getSite().getPage();
        redirecting = true;
        try {
            IEditorPart opened = IDE.openEditor(page, source);
            ITextEditor text = opened instanceof ITextEditor t ? t : opened.getAdapter(ITextEditor.class);
            if (text != null) {
                select(text, source, target.line, generatedLine, generatedColumn);
            }
            if (opened != generatedEditor) {
                page.closeEditor(generatedEditor, false);
            }
        } catch (CoreException e) {
            JavaAsyncConsole.log("Could not open " + source.getFullPath() + ": " + e);
        } finally {
            redirecting = false;
            finished(generatedEditor);
        }
    }

    /** Selects the matching word of the source line, or the whole line; again shortly after, if the editor reset it. */
    private static void select(ITextEditor editor, IFile source, int line, String generatedLine, int generatedColumn) {
        IDocument document = editor.getDocumentProvider().getDocument(editor.getEditorInput());
        if (document == null) {
            return;
        }
        int[] range = selectionFor(document, line, generatedLine, generatedColumn);
        editor.selectAndReveal(range[0], range[1]);
        Display.getCurrent().timerExec(RESELECT_MILLIS, () -> {
            if (editor.getSelectionProvider() != null
                    && editor.getSelectionProvider().getSelection() instanceof ITextSelection current
                    && current.getOffset() != range[0]) {
                editor.selectAndReveal(range[0], range[1]);
            }
        });
    }

    /** The offset and length to select on {@code line} of the source: the word that matches the generated one, or the line. */
    static int[] selectionFor(IDocument document, int line, String generatedLine, int generatedColumn) {
        int target = Math.max(0, Math.min(line, document.getNumberOfLines() - 1));
        try {
            int offset = document.getLineOffset(target);
            int length = document.getLineLength(target);
            String sourceLine = document.get(offset, length).stripTrailing();
            NavigationMapping.WordAt word = generatedLine == null ? null : NavigationMapping.wordAt(generatedLine, generatedColumn);
            NavigationMapping.Columns column = word == null ? null
                    : NavigationMapping.findWord(sourceLine, word.word(), word.occurrence());
            return column == null ? new int[] { offset, sourceLine.length() }
                    : new int[] { offset + column.start(), column.end() - column.start() };
        } catch (BadLocationException e) {
            return new int[] { 0, 0 };
        }
    }

    private static String lineText(IDocument document, int line) {
        try {
            return document.get(document.getLineOffset(line), document.getLineLength(line)).stripTrailing();
        } catch (BadLocationException e) {
            return null;
        }
    }

    private static int lineOffset(IDocument document, int line) {
        try {
            return document.getLineOffset(line);
        } catch (BadLocationException e) {
            return 0;
        }
    }
}

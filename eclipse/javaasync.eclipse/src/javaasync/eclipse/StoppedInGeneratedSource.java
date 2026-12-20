package javaasync.eclipse;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.debug.core.DebugEvent;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.IDebugEventSetListener;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.model.IStackFrame;
import org.eclipse.debug.core.model.IThread;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.lsp4e.LSPEclipseUtils;
import org.eclipse.lsp4e.LanguageServers;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.PlatformUI;

/**
 * When the program stops in a frame that has no line map (a generated Java file whose class file has no SMAP, for
 * example when the injection is switched off), opens the mapped line of the {@code .jasync} source, like
 * {@code debug.ts} of the VS Code extension. The preference {@code debug.openSourceWhenStoppedInGenerated} is
 * {@code auto}, {@code ask} or {@code never}.
 */
public final class StoppedInGeneratedSource implements IDebugEventSetListener {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final Pattern MARKER = Pattern.compile("@javaasync-generated\\s+source=(\\S+)");

    /** Overridable in tests, which have nobody to click on the question. */
    public static volatile boolean answerAsk = false;

    private StoppedInGeneratedSource() {
    }

    /** Starts listening to debug events; safe to call many times. */
    public static void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            DebugPlugin.getDefault().addDebugEventListener(new StoppedInGeneratedSource());
        }
    }

    @Override
    public void handleDebugEvents(DebugEvent[] events) {
        for (DebugEvent event : events) {
            if (event.getKind() == DebugEvent.SUSPEND && isRealStop(event.getDetail())
                    && event.getSource() instanceof IThread thread) {
                String mode = Preferences.getString(Preferences.OPEN_SOURCE_WHEN_STOPPED);
                if (!"never".equals(mode)) {
                    Job job = Job.create("JavaAsync: open the source of the stopped frame", monitor -> {
                        open(thread, mode);
                    });
                    job.setSystem(true);
                    job.schedule();
                }
            }
        }
    }

    /** A stop of the program, not the suspend events that follow an evaluation (details, watches, hovers, Inspect). */
    public static boolean isRealStop(int detail) {
        return detail == DebugEvent.BREAKPOINT || detail == DebugEvent.STEP_END || detail == DebugEvent.UNSPECIFIED;
    }

    private static void open(IThread thread, String mode) {
        try {
            IStackFrame frame = thread.getTopStackFrame();
            if (frame == null) {
                return;
            }
            ILaunch launch = thread.getLaunch();
            Object element = launch == null || launch.getSourceLocator() == null ? null
                    : launch.getSourceLocator().getSourceElement(frame);
            if (!(element instanceof IFile file) || !"java".equals(file.getFileExtension())) {
                return;
            }
            String name = generatedSourceName(file);
            if (name == null) {
                return;
            }
            JavaAsyncApi.LineLocation location = sourceLocation(file, frame.getLineNumber() - 1);
            if (location == null) {
                return;
            }
            if ("ask".equals(mode) && !ask(name)) {
                return;
            }
            Range range = new Range(new Position(location.line, 0), new Position(location.line, 0));
            Display display = PlatformUI.getWorkbench().getDisplay();
            display.asyncExec(() -> LSPEclipseUtils.open(location.uri, range));
        } catch (Exception e) {
            JavaAsyncConsole.log("Debug: the source of the stopped frame could not be opened: " + e);
        }
    }

    /** The name of the {@code .jasync} file in the marker of the first lines of a generated file, or null. */
    static String generatedSourceName(IFile file) throws Exception {
        try (InputStream in = file.getContents()) {
            String head = new String(in.readNBytes(600), StandardCharsets.UTF_8);
            Matcher m = MARKER.matcher(head);
            return m.find() ? m.group(1) : null;
        }
    }

    private static JavaAsyncApi.LineLocation sourceLocation(IFile generated, int line) throws Exception {
        URI uri = LSPEclipseUtils.toUri(generated);
        JavaAsyncApi.LineParams params = new JavaAsyncApi.LineParams(uri.toString(), line);
        CompletableFuture<java.util.Optional<JavaAsyncApi.LineLocation>> answer = LanguageServers
                .forProject(generated.getProject())
                .computeFirst((w, server) -> server instanceof JavaAsyncApi api ? api.sourceLocation(params)
                        : CompletableFuture.completedFuture(null));
        return answer.get(30, TimeUnit.SECONDS).orElse(null);
    }

    private static boolean ask(String name) {
        if (answerAsk) {
            return true;
        }
        boolean[] yes = { false };
        Display display = PlatformUI.getWorkbench().getDisplay();
        display.syncExec(() -> yes[0] = MessageDialog.openQuestion(display.getActiveShell(), "JavaAsync",
                "The program stopped in generated code (" + name + "). Open the source?"));
        return yes[0];
    }

}

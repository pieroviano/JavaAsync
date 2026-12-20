package javaasync.eclipse;

import java.util.function.BiConsumer;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.PlatformUI;

/** Messages to the user: the console always, and a dialog. The dialog is replaced in tests, which have nobody to close it. */
public final class Notifications {

    public enum Severity { INFO, WARNING }

    /** Shows a message; the default opens a dialog. */
    static volatile BiConsumer<Severity, String> sink = Notifications::showDialog;

    /** Replaces where messages go (tests); null brings the dialog back. */
    public static void setSink(BiConsumer<Severity, String> replacement) {
        sink = replacement == null ? Notifications::showDialog : replacement;
    }

    private Notifications() {
    }

    public static void info(String message) {
        show(Severity.INFO, message);
    }

    public static void warning(String message) {
        show(Severity.WARNING, message);
    }

    private static void show(Severity severity, String message) {
        JavaAsyncConsole.log(message);
        sink.accept(severity, message);
    }

    private static void showDialog(Severity severity, String message) {
        if (!PlatformUI.isWorkbenchRunning()) {
            return;
        }
        Display display = PlatformUI.getWorkbench().getDisplay();
        display.asyncExec(() -> {
            if (display.isDisposed()) {
                return;
            }
            if (severity == Severity.WARNING) {
                MessageDialog.openWarning(display.getActiveShell(), "JavaAsync", message);
            } else {
                MessageDialog.openInformation(display.getActiveShell(), "JavaAsync", message);
            }
        });
    }
}

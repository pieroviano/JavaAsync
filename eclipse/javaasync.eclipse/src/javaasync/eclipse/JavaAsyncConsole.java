package javaasync.eclipse;

import java.io.PrintWriter;
import org.eclipse.ui.IViewPart;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.console.ConsolePlugin;
import org.eclipse.ui.console.IConsoleConstants;
import org.eclipse.ui.console.IConsoleView;
import org.eclipse.ui.console.IConsole;
import org.eclipse.ui.console.IConsoleManager;
import org.eclipse.ui.console.MessageConsole;
import org.eclipse.ui.console.MessageConsoleStream;

/** The "JavaAsync" console: the log of the language server and of the plugin ({@code showOutput} shows it). */
public final class JavaAsyncConsole {

    public static final String NAME = "JavaAsync";

    private static MessageConsole console;
    private static MessageConsoleStream stream;

    private JavaAsyncConsole() {
    }

    private static synchronized MessageConsoleStream stream() {
        if (console == null) {
            IConsoleManager manager = ConsolePlugin.getDefault().getConsoleManager();
            for (IConsole existing : manager.getConsoles()) {
                if (NAME.equals(existing.getName()) && existing instanceof MessageConsole mc) {
                    console = mc;
                }
            }
            if (console == null) {
                console = new MessageConsole(NAME, null);
                manager.addConsoles(new IConsole[] { console });
            }
            stream = console.newMessageStream();
        }
        return stream;
    }

    public static void log(String line) {
        try {
            stream().println(line);
        } catch (RuntimeException e) {
            System.err.println("JavaAsync: " + line);
        }
    }

    /** A writer for the message trace of the language server connection. */
    public static PrintWriter writer() {
        return new PrintWriter(new java.io.Writer() {
            private final StringBuilder pending = new StringBuilder();

            @Override
            public synchronized void write(char[] buffer, int offset, int length) {
                pending.append(buffer, offset, length);
                int newline;
                while ((newline = pending.indexOf("\n")) >= 0) {
                    String line = pending.substring(0, newline);
                    pending.delete(0, newline + 1);
                    log(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    /** The text of the console so far, for tests. */
    public static synchronized String text() {
        stream();
        return console.getDocument().get();
    }

    /** Opens the Console view and shows this console. Call it on the UI thread. */
    public static void show() {
        stream();
        IWorkbench workbench = PlatformUI.getWorkbench();
        IWorkbenchWindow window = workbench.getActiveWorkbenchWindow();
        if (window == null && workbench.getWorkbenchWindows().length > 0) {
            window = workbench.getWorkbenchWindows()[0];
        }
        if (window == null || window.getActivePage() == null) {
            return;
        }
        try {
            IViewPart view = window.getActivePage().showView(IConsoleConstants.ID_CONSOLE_VIEW);
            ((IConsoleView) view).display(console);
        } catch (PartInitException e) {
            log("The Console view did not open: " + e);
        }
    }
}

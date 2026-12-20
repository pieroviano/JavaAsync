package javaasync.eclipse;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.lsp4e.server.ProcessStreamConnectionProvider;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.dialogs.PreferencesUtil;

/** Starts the JavaAsync language server as a separate process on a JDK 25 (never in Eclipse's own JVM). */
public class ServerProvider extends ProcessStreamConnectionProvider {

    public static final String SERVER_ID = "javaasync.eclipse.server";

    /** Shows why the server cannot start. Replaced in tests, which have nobody to click a dialog away. */
    static volatile Consumer<String> failureReporter = ServerProvider::showFailureDialog;

    /** The runtime that the last start used. */
    static volatile JdkLocator.Jdk lastJdk;

    @Override
    public void start() throws IOException {
        JdkLocator.Resolution resolution = JdkLocator.resolve();
        if (resolution.jdk() == null) {
            String message = JdkLocator.describeFailure(resolution.tried());
            JavaAsyncConsole.log(message);
            failureReporter.accept(message);
            throw new IOException(message);
        }
        JdkLocator.Jdk jdk = resolution.jdk();
        lastJdk = jdk;
        String jar = BundledServer.jar().getPath();
        List<String> command = new ArrayList<>();
        command.add(jdk.java());
        command.addAll(Preferences.splitArguments(Preferences.getString(Preferences.SERVER_VMARGS)));
        command.add("-jar");
        command.add(jar);
        command.add("--debounce=" + Preferences.getInt(Preferences.SERVER_DEBOUNCE));
        setCommands(command);
        JavaAsyncConsole.log("Language server: " + jar);
        JavaAsyncConsole.log("Runtime: " + jdk.java() + " (Java " + jdk.version() + ", from " + jdk.source() + ")");
        FileWatcher.install();
        Startup.install();
        ProjectSync.serverStarting();
        super.start();
        Process process = getProcess();
        if (process != null) {
            pump(process.getErrorStream());
        }
    }

    @Override
    protected ProcessBuilder createProcessBuilder() {
        return super.createProcessBuilder().redirectError(ProcessBuilder.Redirect.PIPE);
    }

    /** The console reads the standard error of the server, so LSP4E has none to read. */
    @Override
    public InputStream getErrorStream() {
        return null;
    }

    private static void pump(InputStream errors) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(errors, StandardCharsets.UTF_8))) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    JavaAsyncConsole.log(line);
                }
            } catch (IOException e) {
                // The process is gone.
            }
        }, "JavaAsync server output");
        thread.setDaemon(true);
        thread.start();
    }

    private static void showFailureDialog(String message) {
        if (!PlatformUI.isWorkbenchRunning()) {
            return;
        }
        Display display = PlatformUI.getWorkbench().getDisplay();
        display.asyncExec(() -> {
            if (display.isDisposed()) {
                return;
            }
            MessageDialog dialog = new MessageDialog(display.getActiveShell(), "JavaAsync", null, message,
                    MessageDialog.ERROR, new String[] { "Open Preferences", "Close" }, 0);
            if (dialog.open() == 0) {
                PreferencesUtil.createPreferenceDialogOn(display.getActiveShell(), JavaAsyncPreferencePage.ID,
                        new String[] { JavaAsyncPreferencePage.ID }, null).open();
            }
        });
    }
}

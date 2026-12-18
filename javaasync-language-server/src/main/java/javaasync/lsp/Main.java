package javaasync.lsp;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.ExecutionException;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.services.LanguageClient;

/**
 * Starts the language server on standard input and output. Anything else that is printed goes to standard error,
 * which the client shows in its log.
 *
 * <p>Option: {@code --debounce=<ms>}, the delay between the last change and the analysis (default 300).
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        long debounce = 300;
        for (String arg : args) {
            if (arg.startsWith("--debounce=")) {
                debounce = Long.parseLong(arg.substring("--debounce=".length()));
            }
        }
        InputStream in = System.in;
        OutputStream out = System.out;
        System.setOut(new PrintStream(System.err, true)); // stdout is the protocol channel: nothing else may write to it
        JavaAsyncServer server = new JavaAsyncServer(debounce, () -> System.exit(0));
        Launcher<LanguageClient> launcher = Launcher.createLauncher(server, LanguageClient.class, in, out);
        server.connect(launcher.getRemoteProxy());
        launcher.startListening().get();
    }
}

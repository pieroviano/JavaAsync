package javaasync.eclipse;

import java.util.List;
import org.eclipse.lsp4e.LanguageServerWrapper;
import org.eclipse.lsp4e.LanguageServiceAccessor;

/** The running instances of the JavaAsync server in LSP4E. */
public final class ServerControl {

    private ServerControl() {
    }

    public static List<LanguageServerWrapper> wrappers() {
        return LanguageServiceAccessor.getStartedWrappers(null, false).stream()
                .filter(w -> ServerProvider.SERVER_ID.equals(w.serverDefinition.id)).toList();
    }

    /** Stops the server and starts a new one; the open documents are connected to it again. Returns how many restarted. */
    public static int restart() {
        List<LanguageServerWrapper> wrappers = wrappers();
        for (LanguageServerWrapper wrapper : wrappers) {
            JavaAsyncConsole.log("Restarting the language server.");
            wrapper.restart();
        }
        if (wrappers.isEmpty()) {
            JavaAsyncConsole.log("No language server is running; it starts when a .jasync file is opened.");
        }
        return wrappers.size();
    }
}

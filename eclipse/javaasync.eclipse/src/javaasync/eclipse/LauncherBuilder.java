package javaasync.eclipse;

import java.io.PrintWriter;
import org.eclipse.lsp4j.jsonrpc.Launcher;

/**
 * Sends the messages between Eclipse and the language server to the JavaAsync console when the preference
 * "trace.server" is not "off". "verbose" and "messages" trace the same: LSP4J has one level.
 */
public class LauncherBuilder<T> extends Launcher.Builder<T> {

    @Override
    public Launcher.Builder<T> traceMessages(PrintWriter writer) {
        boolean trace = !"off".equals(Preferences.getString(Preferences.TRACE_SERVER));
        return super.traceMessages(trace ? JavaAsyncConsole.writer() : writer);
    }
}

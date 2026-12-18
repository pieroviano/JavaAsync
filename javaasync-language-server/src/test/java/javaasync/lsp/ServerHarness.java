package javaasync.lsp;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;

/** An lsp4j client and the server in one process, connected by pipes: the real JSON-RPC, without a child process. */
final class ServerHarness implements AutoCloseable {

    /** The server's view as the client sees it: the standard methods plus {@code javaasync/*}. */
    interface Remote extends LanguageServer, Protocol {
    }

    static final class Client implements LanguageClient {
        final List<PublishDiagnosticsParams> published = new CopyOnWriteArrayList<>();
        final Map<String, List<org.eclipse.lsp4j.Diagnostic>> latest = new ConcurrentHashMap<>();
        final List<String> logs = new CopyOnWriteArrayList<>();

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams params) {
            published.add(params);
            latest.put(params.getUri(), params.getDiagnostics());
        }

        @Override
        public void showMessage(MessageParams params) {
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams params) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams params) {
            logs.add(params.getMessage());
        }

        long count(String uri) {
            return published.stream().filter(p -> p.getUri().equals(uri)).count();
        }
    }

    final Client client = new Client();
    final JavaAsyncServer server;
    final Remote remote;
    final Path root;
    private final Launcher<Remote> clientLauncher;
    private final Launcher<LanguageClient> serverLauncher;
    private int version = 1;

    ServerHarness(Path root, long debounceMillis) throws IOException {
        this.root = root;
        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 1 << 16);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 1 << 16);
        server = new JavaAsyncServer(debounceMillis, () -> { });
        serverLauncher = Launcher.createLauncher(server, LanguageClient.class, serverIn, serverToClient);
        server.connect(serverLauncher.getRemoteProxy());
        clientLauncher = Launcher.createLauncher(client, Remote.class, clientIn, clientToServer);
        serverLauncher.startListening();
        clientLauncher.startListening();
        remote = clientLauncher.getRemoteProxy();
    }

    org.eclipse.lsp4j.InitializeResult initialize() throws Exception {
        InitializeParams params = new InitializeParams();
        params.setWorkspaceFolders(List.of(new WorkspaceFolder(root.toUri().toString(), "test")));
        org.eclipse.lsp4j.InitializeResult result = remote.initialize(params).get(30, TimeUnit.SECONDS);
        remote.initialized(new org.eclipse.lsp4j.InitializedParams());
        return result;
    }

    String write(String relative, String text) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return file.toUri().toString();
    }

    void open(String uri, String text) {
        remote.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "jasync", version++, text)));
    }

    void change(String uri, String text) {
        remote.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, version++), List.of(new TextDocumentContentChangeEvent(text))));
    }

    void save(String uri) {
        remote.getTextDocumentService().didSave(new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri)));
    }

    /** Waits for a condition; fails with the log of the server if it does not come true. */
    void await(String what, BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("Timed out waiting for " + what + "; server log: " + new ArrayList<>(client.logs));
            }
            Thread.sleep(20);
        }
    }

    @Override
    public void close() throws Exception {
        try {
            remote.shutdown().get(10, TimeUnit.SECONDS);
            remote.exit();
        } finally {
            server.exit();
        }
    }
}

package javaasync.lsp;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.SourceMap;
import javaasync.compiler.ide.Analysis;
import javaasync.compiler.ide.Generated;
import javaasync.compiler.ide.Problem;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionOptions;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.CompletionOptions;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.RenameOptions;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SemanticTokensWithRegistrationOptions;
import org.eclipse.lsp4j.SignatureHelpOptions;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import java.util.function.Supplier;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.SaveOptions;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.ServerInfo;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.TextDocumentSyncOptions;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

/**
 * The language server for {@code .jasync} files.
 *
 * <ul>
 *   <li>Diagnostics are published for every open document, a short time (the debounce) after the last change.
 *       A change in one document also refreshes the other open documents of its project.</li>
 *   <li>On save, a document without errors is generated into the generated-sources folder of its project.
 *       The restrictions of the transformation (JA9xxx) are only known after generating; they are published with
 *       the diagnostics until the next change.</li>
 * </ul>
 *
 * <p>All compiler work runs on one thread, so that the compiler workspaces see one request at a time.
 */
public final class JavaAsyncServer implements LanguageServer, LanguageClientAware, Protocol {

    /** Where the codes of the diagnostics are explained. */
    static final String CODES_URL = "https://github.com/pieroviano/JavaAsync/blob/main/docs/language-spec.md#diagnostic-codes";

    /** How often the build output is checked for classes that lost their SMAP. */
    static final long SMAP_POLL_MILLIS = 1500;

    private final long debounceMillis;
    private final Runnable exitHandler;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "javaasync-analysis");
        t.setDaemon(true);
        return t;
    });
    private final ProjectRegistry projects = new ProjectRegistry();
    private final SmapSync smap = new SmapSync();
    /** Injects the SMAP into the build output: apart from the compiler thread, it only touches files. */
    private final ScheduledExecutorService smapExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "javaasync-smap");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, String> openDocuments = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    /** Documents whose pending analysis must also generate: a later edit or reconfiguration does not cancel a save. */
    private final Set<String> saveRequested = ConcurrentHashMap.newKeySet();
    private final Map<String, List<org.eclipse.lsp4j.Diagnostic>> generationDiagnostics = new ConcurrentHashMap<>();
    /** The generated file of each source (normalized document URI) written in this session. */
    private final Map<String, Path> outputs = new ConcurrentHashMap<>();
    private final LanguageFeatures features = new LanguageFeatures(projects, this::openTextOf);
    private volatile LanguageClient client;
    private boolean shutdown;

    public JavaAsyncServer(long debounceMillis, Runnable exitHandler) {
        this.debounceMillis = debounceMillis;
        this.exitHandler = exitHandler;
        smapExecutor.scheduleWithFixedDelay(() -> {
            try {
                smap.injectAll(projects.all());
            } catch (RuntimeException e) {
                // The next round tries again.
            }
        }, SMAP_POLL_MILLIS, SMAP_POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void connect(LanguageClient client) {
        this.client = client;
    }

    // --- lifecycle ---------------------------------------------------------------------------------------------

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        List<String> roots = new ArrayList<>();
        if (params.getWorkspaceFolders() != null) {
            params.getWorkspaceFolders().stream().map(WorkspaceFolder::getUri).forEach(roots::add);
        }
        if (roots.isEmpty() && params.getRootUri() != null) {
            roots.add(params.getRootUri());
        }
        for (String root : roots) {
            try {
                projects.add(new ProjectConfig(root));
            } catch (RuntimeException e) {
                log(MessageType.Warning, "Ignoring workspace folder " + root + ": " + e);
            }
        }
        ServerCapabilities capabilities = new ServerCapabilities();
        TextDocumentSyncOptions sync = new TextDocumentSyncOptions();
        sync.setOpenClose(true);
        sync.setChange(TextDocumentSyncKind.Full);
        sync.setSave(new SaveOptions(false));
        capabilities.setTextDocumentSync(sync);
        capabilities.setHoverProvider(true);
        capabilities.setCompletionProvider(new CompletionOptions(false, List.of(".")));
        SignatureHelpOptions signatureHelp = new SignatureHelpOptions(List.of("(", ","));
        signatureHelp.setRetriggerCharacters(List.of(","));
        capabilities.setSignatureHelpProvider(signatureHelp);
        capabilities.setDefinitionProvider(true);
        capabilities.setDocumentSymbolProvider(true);
        capabilities.setFoldingRangeProvider(true);
        capabilities.setDocumentHighlightProvider(true);
        SemanticTokensWithRegistrationOptions tokens = new SemanticTokensWithRegistrationOptions(LanguageFeatures.LEGEND);
        tokens.setFull(true);
        capabilities.setSemanticTokensProvider(tokens);
        CodeActionOptions codeActions = new CodeActionOptions(List.of(CodeActionKind.QuickFix));
        capabilities.setCodeActionProvider(codeActions);
        RenameOptions rename = new RenameOptions();
        rename.setPrepareProvider(true);
        capabilities.setRenameProvider(rename);
        InitializeResult result = new InitializeResult(capabilities);
        result.setServerInfo(new ServerInfo("JavaAsync Language Server", version()));
        return CompletableFuture.completedFuture(result);
    }

    @Override
    public void initialized(org.eclipse.lsp4j.InitializedParams params) {
        // The first javac call is slow (S4): do it before the user types.
        executor.execute(() -> {
            try (javaasync.compiler.ide.Workspace w = new javaasync.compiler.ide.Workspace()) {
                w.setDocument("file:///warmup/Warmup.jasync",
                        "class Warmup { async java.util.concurrent.CompletableFuture<String> f() { return \"x\"; } }");
                w.analyze("file:///warmup/Warmup.jasync");
            } catch (RuntimeException | Error e) {
                log(MessageType.Log, "Warm-up failed: " + e);
            }
        });
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        shutdown = true;
        pending.values().forEach(f -> f.cancel(false));
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
        executor.shutdownNow();
        smapExecutor.shutdownNow();
        projects.close();
        exitHandler.run();
    }

    public boolean isShutdown() {
        return shutdown;
    }

    private static String version() {
        String v = JavaAsyncServer.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    // --- text documents ----------------------------------------------------------------------------------------

    private final TextDocumentService textDocuments = new TextDocumentService() {
        @Override
        public void didOpen(DidOpenTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            if (!isFile(uri)) {
                return;
            }
            openDocuments.put(uri, params.getTextDocument().getText());
            projects.forFile(uri).setDocument(uri, params.getTextDocument().getText());
            schedule(uri, 0, false);
        }

        @Override
        public void didChange(DidChangeTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            if (!openDocuments.containsKey(uri) || params.getContentChanges().isEmpty()) {
                return;
            }
            // Full sync: the last change holds the whole text.
            String text = params.getContentChanges().get(params.getContentChanges().size() - 1).getText();
            openDocuments.put(uri, text);
            projects.forFile(uri).setDocument(uri, text);
            generationDiagnostics.remove(normalizeKey(uri));
            schedule(uri, debounceMillis, false);
        }

        @Override
        public void didClose(DidCloseTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            if (openDocuments.remove(uri) == null) {
                return;
            }
            ScheduledFuture<?> f = pending.remove(uri);
            if (f != null) {
                f.cancel(false);
            }
            generationDiagnostics.remove(normalizeKey(uri));
            projects.forFile(uri).closeDocument(uri);
            publish(uri, List.of());
        }

        @Override
        public CompletableFuture<org.eclipse.lsp4j.Hover> hover(HoverParams p) {
            return request("hover", () -> features.hover(p.getTextDocument().getUri(), p.getPosition()));
        }

        @Override
        public CompletableFuture<Either<List<org.eclipse.lsp4j.CompletionItem>, org.eclipse.lsp4j.CompletionList>> completion(
                CompletionParams p) {
            return request("completion", () -> Either.forRight(
                    features.complete(p.getTextDocument().getUri(), p.getPosition())));
        }

        @Override
        public CompletableFuture<org.eclipse.lsp4j.SignatureHelp> signatureHelp(SignatureHelpParams p) {
            return request("signatureHelp", () -> features.signatureHelp(p.getTextDocument().getUri(), p.getPosition()));
        }

        @Override
        public CompletableFuture<Either<List<? extends org.eclipse.lsp4j.Location>, List<? extends org.eclipse.lsp4j.LocationLink>>> definition(
                DefinitionParams p) {
            return request("definition", () -> Either.forLeft(
                    features.definition(p.getTextDocument().getUri(), p.getPosition())));
        }

        @Override
        public CompletableFuture<List<Either<org.eclipse.lsp4j.SymbolInformation, org.eclipse.lsp4j.DocumentSymbol>>> documentSymbol(
                DocumentSymbolParams p) {
            return request("documentSymbol", () -> features.documentSymbols(p.getTextDocument().getUri()).stream()
                    .map(s -> Either.<org.eclipse.lsp4j.SymbolInformation, org.eclipse.lsp4j.DocumentSymbol>forRight(s))
                    .toList());
        }

        @Override
        public CompletableFuture<List<org.eclipse.lsp4j.FoldingRange>> foldingRange(FoldingRangeRequestParams p) {
            return request("foldingRange", () -> features.foldingRanges(p.getTextDocument().getUri()));
        }

        @Override
        public CompletableFuture<List<? extends org.eclipse.lsp4j.DocumentHighlight>> documentHighlight(
                DocumentHighlightParams p) {
            return request("documentHighlight", () -> features.highlights(p.getTextDocument().getUri(), p.getPosition()));
        }

        @Override
        public CompletableFuture<org.eclipse.lsp4j.SemanticTokens> semanticTokensFull(SemanticTokensParams p) {
            return request("semanticTokens", () -> features.semanticTokens(p.getTextDocument().getUri()));
        }

        @Override
        public CompletableFuture<List<Either<org.eclipse.lsp4j.Command, CodeAction>>> codeAction(CodeActionParams p) {
            return request("codeAction", () -> features.codeActions(p.getTextDocument().getUri(),
                    p.getContext().getDiagnostics()).stream()
                    .map(a -> Either.<org.eclipse.lsp4j.Command, CodeAction>forRight(a)).toList());
        }

        @Override
        public CompletableFuture<Either3<org.eclipse.lsp4j.Range, org.eclipse.lsp4j.PrepareRenameResult,
                org.eclipse.lsp4j.PrepareRenameDefaultBehavior>> prepareRename(PrepareRenameParams p) {
            return request("prepareRename", () -> features.prepareRename(p.getTextDocument().getUri(), p.getPosition()));
        }

        @Override
        public CompletableFuture<org.eclipse.lsp4j.WorkspaceEdit> rename(RenameParams p) {
            return request("rename", () -> features.rename(p.getTextDocument().getUri(), p.getPosition(), p.getNewName()));
        }

        @Override
        public void didSave(DidSaveTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            if (!openDocuments.containsKey(uri)) {
                return;
            }
            if (params.getText() != null) {
                openDocuments.put(uri, params.getText());
                projects.forFile(uri).setDocument(uri, params.getText());
            }
            schedule(uri, 0, true);
        }
    };

    private final WorkspaceService workspaceService = new WorkspaceService() {
        @Override
        public void didChangeConfiguration(DidChangeConfigurationParams params) {
            // Settings travel in javaasync/configure.
        }

        @Override
        public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
            // Any change can matter: Java sources and class files are what .jasync documents are analyzed against.
            boolean refresh = !params.getChanges().isEmpty();
            projects.all().forEach(Project::invalidate);
            for (org.eclipse.lsp4j.FileEvent e : params.getChanges()) {
                if (!e.getUri().endsWith(".jasync")) {
                    continue;
                }
                if (e.getType() == FileChangeType.Deleted && !openDocuments.containsKey(e.getUri())) {
                    executor.execute(() -> removeGenerated(e.getUri()));
                }
            }
            if (refresh) {
                executor.execute(() -> new ArrayList<>(openDocuments.keySet()).forEach(u -> schedule(u, debounceMillis, false)));
            }
        }
    };

    @Override
    public TextDocumentService getTextDocumentService() {
        return textDocuments;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return workspaceService;
    }

    // --- javaasync/* -------------------------------------------------------------------------------------------

    @Override
    public void configure(ConfigureParams params) {
        executor.execute(() -> {
            if (params.projects() != null) {
                for (ProjectConfig config : params.projects()) {
                    try {
                        projects.add(config);
                    } catch (RuntimeException e) {
                        log(MessageType.Warning, "Invalid project configuration: " + e);
                    }
                }
            }
            // Documents may now belong to another project.
            openDocuments.forEach((uri, text) -> projects.forFile(uri).setDocument(uri, text));
            new ArrayList<>(openDocuments.keySet()).forEach(u -> schedule(u, 0, false));
        });
    }

    @Override
    public CompletableFuture<InjectSmapResult> injectSmap() {
        return CompletableFuture.supplyAsync(() -> new InjectSmapResult(smap.injectAll(projects.all())), smapExecutor);
    }

    @Override
    public CompletableFuture<GenerateAllResult> generateAll() {
        return CompletableFuture.supplyAsync(() -> {
            int generated = 0;
            List<String> failed = new ArrayList<>();
            Set<Path> written = new HashSet<>();
            for (Project project : projects.all()) {
                for (String uri : project.workspace().documents()) {
                    Path source = pathOf(uri);
                    if (source == null || !project.hasSource(source) || projects.forFile(uri) != project) {
                        continue;
                    }
                    Optional<Path> out = generate(project, uri, source);
                    if (out.isPresent()) {
                        generated++;
                        written.add(out.get());
                    } else {
                        failed.add(uri);
                    }
                }
                removeOrphans(project, written);
            }
            for (String uri : openDocuments.keySet()) {
                publishFor(uri);
            }
            return new GenerateAllResult(generated, failed.size(), failed);
        }, executor);
    }

    @Override
    public CompletableFuture<LineLocation> generatedLocation(LineParams params) {
        return CompletableFuture.supplyAsync(() -> {
            Path source = pathOf(params.uri());
            if (source == null) {
                return null;
            }
            Project project = projects.forFile(params.uri());
            Path java = outputFor(project, params.uri(), source);
            if (java != null && !Files.isRegularFile(java)) {
                // Not generated yet, or the build folder was cleaned: do it now (nothing is written for a document with errors).
                java = generate(project, params.uri(), source).orElse(null);
            }
            if (java == null || !Files.isRegularFile(java)) {
                return null;
            }
            Optional<SourceMap> map = GeneratedFiles.readMap(java);
            if (map.isEmpty()) {
                return null;
            }
            List<Integer> lines = map.get().generatedLines(params.line() + 1);
            // A line without statements (blank, comment) maps to nothing: use the nearest line above that does.
            for (int l = params.line(); lines.isEmpty() && l >= 1; l--) {
                lines = map.get().generatedLines(l);
            }
            return lines.isEmpty() ? null : new LineLocation(java.toUri().toString(), lines.get(0) - 1, lines.stream().map(l -> l - 1).toList());
        }, executor);
    }

    @Override
    public CompletableFuture<LineLocation> sourceLocation(LineParams params) {
        return CompletableFuture.supplyAsync(() -> {
            Path java = pathOf(params.uri());
            if (java == null) {
                return null;
            }
            Optional<SourceMap> map = GeneratedFiles.readMap(java);
            if (map.isEmpty()) {
                return null;
            }
            String sourceUri = sourceOf(java);
            int line = map.get().sourceLine(params.line() + 1);
            return sourceUri == null || line < 1 ? null : new LineLocation(sourceUri, line - 1);
        }, executor);
    }

    // --- the work ----------------------------------------------------------------------------------------------

    /** Runs a language feature on the compiler thread. Refusals (rename) reach the client; other failures are logged. */
    private <T> CompletableFuture<T> request(String name, Supplier<T> work) {
        return CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            try {
                return work.get();
            } catch (ResponseErrorException e) {
                throw e;
            } catch (RuntimeException | StackOverflowError e) {
                log(MessageType.Error, name + " failed: " + e);
                return null;
            } finally {
                long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (millis > 150) {
                    log(MessageType.Log, name + " took " + millis + " ms");
                }
            }
        }, executor);
    }

    private String openTextOf(String normalizedUri) {
        for (Map.Entry<String, String> e : openDocuments.entrySet()) {
            if (normalizeKey(e.getKey()).equals(normalizedUri)) {
                return e.getValue();
            }
        }
        return null;
    }

    private void schedule(String uri, long delayMillis, boolean save) {
        if (shutdown || executor.isShutdown()) {
            return;
        }
        if (save) {
            saveRequested.add(uri);
        }
        ScheduledFuture<?> previous = pending.get(uri);
        if (previous != null) {
            previous.cancel(false);
        }
        ScheduledFuture<?>[] self = new ScheduledFuture<?>[1];
        self[0] = executor.schedule(() -> {
            pending.remove(uri, self[0]);
            diagnose(uri, saveRequested.remove(uri));
        }, delayMillis, TimeUnit.MILLISECONDS);
        pending.put(uri, self[0]);
    }

    /** Publishes the diagnostics of a document and, after the first, those of the other open documents of its project. */
    private void diagnose(String uri, boolean save) {
        if (!openDocuments.containsKey(uri)) {
            return;
        }
        try {
            Project project = projects.forFile(uri);
            boolean clean = publishFor(uri);
            if (save && clean) {
                Path source = pathOf(uri);
                if (source != null) {
                    generate(project, uri, source);
                    publishFor(uri);
                }
            }
            for (String other : new ArrayList<>(openDocuments.keySet())) {
                if (!other.equals(uri) && projects.forFile(other) == project) {
                    publishFor(other);
                }
            }
        } catch (RuntimeException | StackOverflowError e) {
            log(MessageType.Error, "Analysis of " + uri + " failed: " + e);
        }
    }

    /**
     * Analyzes a document and publishes its problems, with the restrictions found by the last generation (an edit
     * forgets them).
     *
     * @return true if the document has no errors
     */
    private boolean publishFor(String uri) {
        Project project = projects.forFile(uri);
        Analysis analysis;
        try {
            analysis = project.analyze(uri);
        } catch (IllegalArgumentException e) {
            return false; // closed in the meantime
        }
        analysis.failure().ifPresent(f -> log(MessageType.Error, "The analysis of " + uri + " failed: " + f));
        LineIndex index = new LineIndex(analysis.text());
        List<org.eclipse.lsp4j.Diagnostic> diagnostics = new ArrayList<>();
        for (Problem p : analysis.problems()) {
            diagnostics.add(toLsp(p.diagnostic(), index.position(p.range().start()),
                    index.position(Math.max(p.range().end(), Math.min(p.range().start() + 1, analysis.text().length())))));
        }
        diagnostics.addAll(generationDiagnostics.getOrDefault(normalizeKey(uri), List.of()));
        publish(uri, diagnostics);
        return !analysis.hasErrors();
    }

    private void publish(String uri, List<org.eclipse.lsp4j.Diagnostic> diagnostics) {
        LanguageClient c = client;
        if (c != null) {
            c.publishDiagnostics(new PublishDiagnosticsParams(uri, diagnostics));
        }
    }

    static org.eclipse.lsp4j.Diagnostic toLsp(Diagnostic d, org.eclipse.lsp4j.Position start,
                                              org.eclipse.lsp4j.Position end) {
        org.eclipse.lsp4j.Diagnostic result = new org.eclipse.lsp4j.Diagnostic(new org.eclipse.lsp4j.Range(start, end),
                d.message(), d.isError() ? org.eclipse.lsp4j.DiagnosticSeverity.Error
                        : org.eclipse.lsp4j.DiagnosticSeverity.Warning, "javaasync", d.code().id());
        result.setCodeDescription(new org.eclipse.lsp4j.DiagnosticCodeDescription(CODES_URL));
        return result;
    }

    /**
     * Generates one document and writes the files. Returns the Java file, or empty if the document has errors (the
     * restrictions of the transformation are remembered as diagnostics).
     */
    private Optional<Path> generate(Project project, String uri, Path source) {
        Generated g = project.workspace().generate(uri);
        List<org.eclipse.lsp4j.Diagnostic> extra = new ArrayList<>();
        String text = openTextOf(normalizeKey(uri));
        LineIndex index = text == null ? null : new LineIndex(text);
        for (Diagnostic d : g.diagnostics()) {
            String id = d.code().id();
            if ((id.startsWith("JA9") || id.equals("JA0003")) && index != null) {
                int offset = index.offset(d.line(), d.column());
                extra.add(toLsp(d, index.position(offset), index.position(Math.min(offset + 1, text.length()))));
            }
        }
        if (!extra.isEmpty()) {
            generationDiagnostics.put(normalizeKey(uri), extra);
        } else {
            generationDiagnostics.remove(normalizeKey(uri));
        }
        if (g.javaSource().isEmpty() || g.sourceMap().isEmpty() || g.hasErrors()) {
            if (g.diagnostics().isEmpty()) {
                log(MessageType.Warning, source.getFileName() + ": nothing generated, a document it needs has errors");
            }
            return Optional.empty();
        }
        Path java = project.generatedRootFor(source).resolve(g.outputPath());
        try {
            Path previous = outputs.put(g.uri(), java);
            GeneratedFiles.write(java, g.javaSource().get(), g.sourceMap().get(), projectPath(project, source));
            if (previous != null && !previous.equals(java)) {
                GeneratedFiles.delete(previous, project.generatedRootFor(source));
            }
            log(MessageType.Log, "Generated " + java);
            return Optional.of(java);
        } catch (IOException e) {
            log(MessageType.Error, "Cannot write " + java + ": " + e);
            return Optional.empty();
        }
    }

    private void removeGenerated(String uri) {
        Path java = outputs.remove(normalizeKey(uri));
        if (java == null) {
            return;
        }
        Project project = projects.forFile(uri);
        try {
            for (Path root : project.generatedRoots()) {
                if (java.startsWith(root)) {
                    GeneratedFiles.delete(java, root);
                }
            }
        } catch (IOException e) {
            log(MessageType.Warning, "Cannot delete " + java + ": " + e);
        }
    }

    /** Deletes generated files that no source produces any more (a renamed or removed source). */
    private void removeOrphans(Project project, Set<Path> keep) {
        for (Path root : project.generatedRoots()) {
            for (Path java : GeneratedFiles.find(root)) {
                // A source with errors keeps its last good Java: only files without any source are orphans.
                if (!keep.contains(java) && sourceOf(java) == null) {
                    try {
                        GeneratedFiles.delete(java, root);
                        log(MessageType.Log, "Removed " + java + ": no source generates it");
                    } catch (IOException e) {
                        log(MessageType.Warning, "Cannot delete " + java + ": " + e);
                    }
                }
            }
        }
    }

    private Path outputFor(Project project, String uri, Path source) {
        Path known = outputs.get(normalizeKey(uri));
        if (known != null) {
            return known;
        }
        try {
            String out = project.workspace().generate(uri).outputPath();
            return out.isEmpty() ? null : project.generatedRootFor(source).resolve(out);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The document that generated a file: this session's record, or the document at the same package path. */
    private String sourceOf(Path java) {
        for (Map.Entry<String, Path> e : outputs.entrySet()) {
            if (e.getValue().equals(java)) {
                return e.getKey();
            }
        }
        for (Project project : projects.all()) {
            for (Path root : project.generatedRoots()) {
                if (java.startsWith(root)) {
                    String relative = root.relativize(java).toString().replace('\\', '/');
                    String suffix = "/" + relative.substring(0, relative.length() - ".java".length()) + ".jasync";
                    for (String doc : project.workspace().documents()) {
                        if (doc.endsWith(suffix)) {
                            return doc;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String projectPath(Project project, Path source) {
        Path file = source.toAbsolutePath().normalize();
        return (file.startsWith(project.root()) ? project.root().relativize(file) : file).toString().replace('\\', '/');
    }

    /** The key of a document in the compiler workspace: the same URI whatever the case of the drive letter. */
    static String normalizeKey(String uri) {
        Path p = pathOf(uri);
        if (p == null) {
            return uri;
        }
        String key = p.toUri().toString();
        if (key.matches("(?s)file:///[A-Za-z]:.*")) {
            key = key.substring(0, 8) + Character.toUpperCase(key.charAt(8)) + key.substring(9);
        }
        return key;
    }

    static Path pathOf(String uri) {
        try {
            URI parsed = URI.create(uri);
            return "file".equalsIgnoreCase(parsed.getScheme()) ? Path.of(parsed).toAbsolutePath().normalize() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isFile(String uri) {
        return pathOf(uri) != null;
    }

    private void log(MessageType type, String message) {
        LanguageClient c = client;
        if (c != null) {
            c.logMessage(new MessageParams(type, message));
        }
    }

    /** Test hook: waits until all work queued so far has run. */
    void await() throws Exception {
        executor.submit(() -> { }).get();
    }

    Map<String, Path> outputsForTest() {
        return new LinkedHashMap<>(outputs);
    }
}

package javaasync.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javaasync.lsp.Protocol.ConfigureParams;
import javax.tools.ToolProvider;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The language features over real JSON-RPC; cursor positions are marked with {@code |} in the sources. */
class FeaturesTest {

    /** The method body goes where {@code BODY} is; it holds the cursor marker. */
    static final String HELLO = """
            package demo;

            import java.util.ArrayList;
            import java.util.List;
            import java.util.concurrent.CompletableFuture;

            public class Hello {
                private int counter;

                /**
                 * Loads a value.
                 * @param key the key to load
                 */
                CompletableFuture<String> load(String key) {
                    return CompletableFuture.completedFuture(key);
                }

                public async CompletableFuture<String> greet(String name) {
                    String value = await load(name);
                    List<String> list = new ArrayList<>();
            BODY
                    return value;
                }

                void plain(int n) {
                    int m = n;
                }

                int twice(int a, String b) {
                    return a * 2;
                }
            }
            """;

    @TempDir
    Path dir;

    ServerHarness h;
    String uri;
    String text;
    int cursor;

    @BeforeEach
    void start() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        h = new ServerHarness(dir, 50);
        h.initialize();
    }

    @AfterEach
    void stop() throws Exception {
        h.close();
    }

    /** Opens Hello.jasync with the marked body; sets {@link #text} (without the marker) and {@link #cursor}. */
    private void open(String body) throws Exception {
        openFile("src/main/jasync/demo/Hello.jasync", HELLO.replace("BODY", body));
    }

    private void openFile(String relative, String marked) throws Exception {
        cursor = Math.max(marked.indexOf('|'), 0);
        text = marked.contains("|") ? marked.replace("|", "") : marked;
        uri = h.write(relative, text);
        h.open(uri, text);
        h.await("diagnostics", () -> h.client.latest.containsKey(uri));
    }

    private Position position(int offset) {
        return new LineIndex(text).position(offset);
    }

    private Position cursorPosition() {
        return position(cursor);
    }

    private TextDocumentIdentifier id() {
        return new TextDocumentIdentifier(uri);
    }

    private <T> T get(java.util.concurrent.CompletableFuture<T> f) throws Exception {
        return f.get(60, TimeUnit.SECONDS);
    }

    private List<CompletionItem> completion() throws Exception {
        var result = get(h.remote.getTextDocumentService().completion(new CompletionParams(id(), cursorPosition())));
        assertFalse(result.isLeft());
        return result.getRight().getItems();
    }

    private static Set<String> labels(List<CompletionItem> items) {
        return items.stream().map(CompletionItem::getLabel).collect(Collectors.toSet());
    }

    private static String hoverText(Hover hover) {
        return hover.getContents().getRight().getValue();
    }

    private String slice(org.eclipse.lsp4j.Range r) {
        LineIndex index = new LineIndex(text);
        return text.substring(index.offset(r.getStart().getLine() + 1, r.getStart().getCharacter() + 1),
                index.offset(r.getEnd().getLine() + 1, r.getEnd().getCharacter() + 1));
    }

    // --- capabilities

    @Test
    void initializeAdvertisesTheFeatures() throws Exception {
        var caps = new ServerHarness(dir, 300).initialize().getCapabilities();
        assertTrue(caps.getHoverProvider().getLeft());
        assertEquals(List.of("."), caps.getCompletionProvider().getTriggerCharacters());
        assertEquals(List.of("(", ","), caps.getSignatureHelpProvider().getTriggerCharacters());
        assertTrue(caps.getDefinitionProvider().getLeft());
        assertTrue(caps.getDocumentSymbolProvider().getLeft());
        assertTrue(caps.getFoldingRangeProvider().getLeft());
        assertTrue(caps.getDocumentHighlightProvider().getLeft());
        assertTrue(caps.getRenameProvider().getRight().getPrepareProvider());
        assertEquals(LanguageFeatures.TOKEN_TYPES, caps.getSemanticTokensProvider().getLegend().getTokenTypes());
        assertEquals(List.of("quickfix"), caps.getCodeActionProvider().getRight().getCodeActionKinds());
    }

    // --- hover

    @Test
    void hoverOnALocalShowsItsType() throws Exception {
        open("        String other = val|ue;");
        Hover hover = get(h.remote.getTextDocumentService().hover(new HoverParams(id(), cursorPosition())));
        assertTrue(hoverText(hover).contains("String value"), hoverText(hover));
        assertEquals("value", slice(hover.getRange()));
    }

    @Test
    void hoverOnAMethodCallShowsTheSignatureAndTheJavadoc() throws Exception {
        open("        String other = lo|ad(name).toString();");
        Hover hover = get(h.remote.getTextDocumentService().hover(new HoverParams(id(), cursorPosition())));
        String md = hoverText(hover);
        assertTrue(md.contains("CompletableFuture<String> load(String key)"), md);
        assertTrue(md.contains("Loads a value."), md);
        assertTrue(md.contains("*@param* key the key to load"), md);
        assertTrue(md.contains("in `Hello`"), md);
    }

    @Test
    void hoverOnAwaitShowsTheAwaitedType() throws Exception {
        open("");
        cursor = text.indexOf("await") + 2;
        Hover hover = get(h.remote.getTextDocumentService().hover(new HoverParams(id(), cursorPosition())));
        assertTrue(hoverText(hover).contains("CompletableFuture<String> \u2192 String"), hoverText(hover));
        assertEquals("await", slice(hover.getRange()));
    }

    @Test
    void hoverOnNothingIsNull() throws Exception {
        open("");
        cursor = text.indexOf("package") + 2;
        assertNull(get(h.remote.getTextDocumentService().hover(new HoverParams(id(), cursorPosition()))));
    }

    // --- completion

    @Test
    void completionAfterADotListsMembers() throws Exception {
        open("        value.|");
        List<CompletionItem> items = completion();
        assertTrue(labels(items).containsAll(Set.of("toUpperCase", "length")), labels(items).toString());
        CompletionItem upper = items.stream().filter(i -> i.getLabel().equals("toUpperCase")).findFirst().orElseThrow();
        assertEquals(org.eclipse.lsp4j.CompletionItemKind.Method, upper.getKind());
        assertTrue(upper.getDetail().contains("String toUpperCase("), upper.getDetail());
        assertTrue(upper.getDetail().contains("overloads"), upper.getDetail());
        CompletionItem length = items.stream().filter(i -> i.getLabel().equals("length")).findFirst().orElseThrow();
        assertEquals("length()$0", length.getTextEdit().getLeft().getNewText());
        assertEquals(org.eclipse.lsp4j.InsertTextFormat.Snippet, length.getInsertTextFormat());
    }

    @Test
    void completionOfAScopeNameReplacesTheWord() throws Exception {
        open("        li|");
        List<CompletionItem> items = completion();
        assertTrue(labels(items).containsAll(Set.of("list", "List", "value", "name", "counter", "load", "await")),
                labels(items).toString());
        CompletionItem list = items.stream().filter(i -> i.getLabel().equals("list")).findFirst().orElseThrow();
        assertEquals("li", slice(list.getTextEdit().getLeft().getRange()));
        assertEquals("java.util.List<java.lang.String> list".replace("java.util.", "").replace("java.lang.", ""),
                list.getDetail());
    }

    @Test
    void completionOffersAsyncForMembersAndNoAwaitOutsideAsync() throws Exception {
        open("");
        cursor = text.indexOf("    void plain");
        assertTrue(labels(completion()).contains("async"));
        cursor = text.indexOf("int m = n;") + "int m = ".length();
        Set<String> inPlain = labels(completion());
        assertTrue(inPlain.contains("n"));
        assertFalse(inPlain.contains("await"));
        assertFalse(inPlain.contains("value"));
    }

    @Test
    void completionDoesNotChangeTheDocument() throws Exception {
        open("        value.|");
        completion();
        h.change(uri, text);
        h.await("republished", () -> h.client.count(uri) >= 2);
        assertTrue(h.client.latest.get(uri).stream().anyMatch(d -> d.getMessage().getLeft().contains("")));
        // The dot is a syntax error, and it is reported at the user's text, not at the placeholder.
        assertTrue(h.client.latest.get(uri).stream().noneMatch(d -> d.getMessage().getLeft().contains("__jacursor__")));
    }

    // --- signature help

    @Test
    void signatureHelpShowsTheOverloadAndTheArgument() throws Exception {
        open("        int x = twice(1, |);");
        SignatureHelp help = get(h.remote.getTextDocumentService().signatureHelp(
                new SignatureHelpParams(id(), cursorPosition())));
        assertEquals(1, help.getActiveParameter());
        var sig = help.getSignatures().get(help.getActiveSignature());
        assertEquals("int twice(int a, String b)", sig.getLabel());
        assertEquals("String b", sig.getParameters().get(1).getLabel().getLeft());
    }

    @Test
    void signatureHelpInAnUnfinishedCall() throws Exception {
        open("        load(|\n        int k = 1;");
        SignatureHelp help = get(h.remote.getTextDocumentService().signatureHelp(
                new SignatureHelpParams(id(), cursorPosition())));
        assertEquals("CompletableFuture<String> load(String key)", help.getSignatures().get(0).getLabel());
        assertEquals(0, help.getActiveParameter());
        assertTrue(help.getSignatures().get(0).getDocumentation().getRight().getValue().contains("Loads a value."));
    }

    // --- definition

    @Test
    void definitionOfALocalGoesToItsDeclaration() throws Exception {
        open("        String other = val|ue;");
        Location l = definition().get(0);
        assertEquals(uri, l.getUri().replace("file:///C:", "file:///c:").equals(uri) ? uri : l.getUri());
        assertEquals("value", slice(l.getRange()));
        assertEquals(position(text.indexOf("value = await")).getLine(), l.getRange().getStart().getLine());
    }

    @Test
    void definitionOfAMethodInTheFile() throws Exception {
        open("        String other = lo|ad(name).toString();");
        Location l = definition().get(0);
        assertEquals("load", slice(l.getRange()));
        assertEquals(position(text.indexOf("load(String key)")).getLine(), l.getRange().getStart().getLine());
    }

    @Test
    void definitionIntoAnotherJasyncFile() throws Exception {
        String other = h.write("src/main/jasync/demo/Other.jasync", """
                package demo;

                public class Other {
                    public static int answer() {
                        return 42;
                    }
                }
                """);
        openFile("src/main/jasync/demo/Use.jasync", """
                package demo;

                public class Use {
                    int f() {
                        return Other.ans|wer();
                    }
                }
                """);
        List<Location> locations = definition();
        assertEquals(1, locations.size());
        assertTrue(locations.get(0).getUri().toLowerCase().endsWith("/demo/other.jasync"), locations.get(0).getUri());
        assertEquals(3, locations.get(0).getRange().getStart().getLine());
        assertEquals(22, locations.get(0).getRange().getStart().getCharacter());
        assertNotNull(other);
    }

    @Test
    void definitionIntoAJavaSourceOfTheProject() throws Exception {
        Path javaSource = dir.resolve("src/main/java/demo/Util.java");
        Files.createDirectories(javaSource.getParent());
        Files.writeString(javaSource, """
                package demo;

                // twice(int) is not it
                public class Util {
                    static final int LIMIT = 3;

                    public static int twice(int x) { return x * 2; }

                    public static int twice(int x, int y) { return x * y; }

                    public static class Inner {
                        public static String name() { return "inner"; }
                    }
                }
                """);
        Path classes = dir.resolve("target/classes");
        Files.createDirectories(classes);
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(),
                javaSource.toString());
        assertEquals(0, result);
        h.remote.configure(new ConfigureParams(List.of(new ProjectConfig(dir.toUri().toString(),
                List.of(classes.toString()), null, null, null, null))));
        openFile("src/main/jasync/demo/Use.jasync", """
                package demo;

                public class Use {
                    int f() {
                        int a = Util.tw|ice(1, 2);
                        String s = Util.Inner.na|me();
                        return a;
                    }
                }
                """);
        Location twice = definition().get(0);
        assertTrue(twice.getUri().endsWith("/src/main/java/demo/Util.java"), twice.getUri());
        assertEquals(8, twice.getRange().getStart().getLine(), "the two-argument overload");
        cursor = text.indexOf("na" + "me()") + 2;
        Location name = definition().get(0);
        assertEquals(11, name.getRange().getStart().getLine());
    }

    @Test
    void definitionOfAJdkMethodIsEmpty() throws Exception {
        open("        String s = value.tri|m();");
        assertTrue(definition().isEmpty());
    }

    private List<Location> definition() throws Exception {
        var result = get(h.remote.getTextDocumentService().definition(new DefinitionParams(id(), cursorPosition())));
        return new ArrayList<>(result.getLeft());
    }

    // --- outline, folding, highlights

    @Test
    void documentSymbolsAreNested() throws Exception {
        open("");
        var symbols = get(h.remote.getTextDocumentService().documentSymbol(new DocumentSymbolParams(id())));
        assertEquals(1, symbols.size());
        DocumentSymbol hello = symbols.get(0).getRight();
        assertEquals("Hello", hello.getName());
        assertEquals(org.eclipse.lsp4j.SymbolKind.Class, hello.getKind());
        assertEquals(List.of("counter", "load", "greet", "plain", "twice"),
                hello.getChildren().stream().map(DocumentSymbol::getName).toList());
        DocumentSymbol greet = hello.getChildren().get(2);
        assertEquals("greet", slice(greet.getSelectionRange()));
        assertTrue(slice(greet.getRange()).startsWith("public async"));
        assertEquals("(String name) : CompletableFuture<String>", greet.getDetail());
    }

    @Test
    void foldingRangesCoverBlocksCommentsAndImports() throws Exception {
        open("");
        List<FoldingRange> ranges = get(h.remote.getTextDocumentService().foldingRange(
                new FoldingRangeRequestParams(id())));
        Position classStart = position(text.indexOf("public class"));
        assertTrue(ranges.stream().anyMatch(r -> r.getStartLine() == classStart.getLine() && r.getKind() == null));
        assertTrue(ranges.stream().anyMatch(r -> "comment".equals(r.getKind())));
        assertTrue(ranges.stream().anyMatch(r -> "imports".equals(r.getKind()) && r.getStartLine() == 2
                && r.getEndLine() == 4));
        for (FoldingRange r : ranges) {
            assertTrue(r.getEndLine() > r.getStartLine());
        }
    }

    @Test
    void highlightsMarkDeclarationAndUses() throws Exception {
        open("        String other = val|ue;");
        List<? extends DocumentHighlight> highlights = get(h.remote.getTextDocumentService()
                .documentHighlight(new DocumentHighlightParams(id(), cursorPosition())));
        assertEquals(3, highlights.size());
        assertEquals(org.eclipse.lsp4j.DocumentHighlightKind.Write, highlights.get(0).getKind());
        assertTrue(highlights.stream().allMatch(x -> slice(x.getRange()).equals("value")));
    }

    @Test
    void semanticTokensEncodeNamesAndKeywords() throws Exception {
        open("");
        SemanticTokens tokens = get(h.remote.getTextDocumentService().semanticTokensFull(
                new SemanticTokensParams(id())));
        List<Integer> data = tokens.getData();
        assertEquals(0, data.size() % 5);
        LineIndex index = new LineIndex(text);
        Map<String, List<String>> byText = new java.util.HashMap<>();
        int line = 0;
        int start = 0;
        for (int i = 0; i < data.size(); i += 5) {
            line += data.get(i);
            start = data.get(i) == 0 ? start + data.get(i + 1) : data.get(i + 1);
            int offset = index.offset(line + 1, start + 1);
            String word = text.substring(offset, offset + data.get(i + 2));
            byText.computeIfAbsent(word, k -> new ArrayList<>()).add(LanguageFeatures.TOKEN_TYPES.get(data.get(i + 3))
                    + "/" + data.get(i + 4));
        }
        assertTrue(byText.get("async").contains("keyword/0"), byText.toString());
        assertTrue(byText.get("await").contains("keyword/0"));
        int declarationAndAsync = (1 << LanguageFeatures.TOKEN_MODIFIERS.indexOf("declaration"))
                | (1 << LanguageFeatures.TOKEN_MODIFIERS.indexOf("async"));
        assertTrue(byText.get("greet").contains("method/" + declarationAndAsync), byText.toString());
        assertTrue(byText.get("name").stream().anyMatch(s -> s.startsWith("parameter/")));
        assertTrue(byText.get("counter").stream().anyMatch(s -> s.startsWith("property/")));
    }

    // --- quick fixes

    private List<CodeAction> actions(Diagnostic d) throws Exception {
        var result = get(h.remote.getTextDocumentService().codeAction(new CodeActionParams(id(), d.getRange(),
                new CodeActionContext(List.of(d)))));
        return result.stream().map(e -> e.getRight()).toList();
    }

    private Diagnostic diagnostic(String code) throws Exception {
        h.await("diagnostic " + code, () -> h.client.latest.getOrDefault(uri, List.of()).stream()
                .anyMatch(d -> code.equals(d.getCode().getLeft())));
        return h.client.latest.get(uri).stream().filter(d -> code.equals(d.getCode().getLeft())).findFirst()
                .orElseThrow();
    }

    /** The text after applying the edits of an action. */
    private String apply(CodeAction action) {
        List<TextEdit> edits = new ArrayList<>(action.getEdit().getChanges().get(uri));
        LineIndex index = new LineIndex(text);
        edits.sort((a, b) -> index.offset(b.getRange().getStart().getLine() + 1, b.getRange().getStart().getCharacter() + 1)
                - index.offset(a.getRange().getStart().getLine() + 1, a.getRange().getStart().getCharacter() + 1));
        String result = text;
        for (TextEdit e : edits) {
            int s = index.offset(e.getRange().getStart().getLine() + 1, e.getRange().getStart().getCharacter() + 1);
            int end = index.offset(e.getRange().getEnd().getLine() + 1, e.getRange().getEnd().getCharacter() + 1);
            result = result.substring(0, s) + e.getNewText() + result.substring(end);
        }
        return result;
    }

    @Test
    void quickFixWrapsAnInvalidReturnType() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                public class Fix {
                    public async String name() {
                        return "x";
                    }
                }
                """);
        CodeAction action = actions(diagnostic("JA1004")).get(0);
        assertEquals("Change the return type to CompletableFuture<String>", action.getTitle());
        String fixed = apply(action);
        assertTrue(fixed.contains("import java.util.concurrent.CompletableFuture;"), fixed);
        assertTrue(fixed.contains("public async CompletableFuture<String> name()"), fixed);
        h.change(uri, fixed);
        h.await("clean", () -> h.client.latest.get(uri).isEmpty());
    }

    @Test
    void quickFixTurnsVoidIntoAVoidFuture() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Fix {
                    public async void run() {
                    }
                }
                """);
        String fixed = apply(actions(diagnostic("JA1004")).get(0));
        assertTrue(fixed.contains("public async CompletableFuture<Void> run()"), fixed);
        assertEquals(1, fixed.split("import java.util.concurrent.CompletableFuture;", -1).length - 1);
    }

    @Test
    void quickFixRemovesSynchronizedAndThrows() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Fix {
                    public synchronized async CompletableFuture<String> a() {
                        return CompletableFuture.completedFuture("a");
                    }

                    public async CompletableFuture<String> b() throws Exception {
                        return CompletableFuture.completedFuture("b");
                    }
                }
                """);
        String fixedSync = apply(actions(diagnostic("JA1006")).get(0));
        assertTrue(fixedSync.contains("public async CompletableFuture<String> a()"), fixedSync);
        String fixedThrows = apply(actions(diagnostic("JA1005")).get(0));
        assertTrue(fixedThrows.contains("b() {"), fixedThrows);
        assertFalse(fixedThrows.contains("throws"));
    }

    @Test
    void quickFixRemovesAsyncFromAMethodWithoutABody() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public abstract class Fix {
                    public abstract async CompletableFuture<String> a();
                }
                """);
        String fixed = apply(actions(diagnostic("JA1003")).get(0));
        assertTrue(fixed.contains("public abstract CompletableFuture<String> a();"), fixed);
    }

    @Test
    void quickFixAddsAwait() throws Exception {
        open("        String direct = load(name);");
        Diagnostic d = diagnostic("JA0002");
        List<CodeAction> actions = actions(d);
        assertEquals("Add 'await'", actions.get(0).getTitle());
        assertTrue(apply(actions.get(0)).contains("String direct = await load(name);"));
        h.change(uri, apply(actions.get(0)));
        h.await("clean", () -> h.client.latest.get(uri).isEmpty());
    }

    @Test
    void quickFixImportsAMissingType() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                public class Fix {
                    CompletableFuture<String> a() {
                        return null;
                    }
                }
                """);
        CodeAction action = actions(diagnostic("JA0002")).get(0);
        assertEquals("Import java.util.concurrent.CompletableFuture", action.getTitle());
        String fixed = apply(action);
        assertTrue(fixed.startsWith("package demo;\n\nimport java.util.concurrent.CompletableFuture;\n"), fixed);
    }

    @Test
    void quickFixMakesTheMethodAsyncWhereAwaitIsUsed() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Fix {
                    CompletableFuture<String> load() {
                        return CompletableFuture.completedFuture("x");
                    }

                    public void run() {
                        String s = await load();
                    }
                }
                """);
        h.await("errors", () -> !h.client.latest.getOrDefault(uri, List.of()).isEmpty());
        List<CodeAction> all = new ArrayList<>();
        for (Diagnostic d : h.client.latest.get(uri)) {
            all.addAll(actions(d));
        }
        CodeAction make = all.stream().filter(a -> a.getTitle().equals("Make 'run' async")).findFirst()
                .orElseThrow(() -> new AssertionError(all.stream().map(CodeAction::getTitle).toList() + " "
                        + h.client.latest.get(uri)));
        String fixed = apply(make);
        assertTrue(fixed.contains("public async CompletableFuture<Void> run()"), fixed);
        h.change(uri, fixed);
        h.await("clean", () -> h.client.latest.get(uri).isEmpty());
    }

    @Test
    void quickFixMakeAsyncKeepsACompletionStageReturnType() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.CompletionStage;

                public class Fix {
                    CompletableFuture<String> load() {
                        return CompletableFuture.completedFuture("x");
                    }

                    CompletionStage<String> run() {
                        String s = await load();
                        return s;
                    }
                }
                """);
        h.await("errors", () -> !h.client.latest.getOrDefault(uri, List.of()).isEmpty());
        List<CodeAction> all = new ArrayList<>();
        for (Diagnostic d : h.client.latest.get(uri)) {
            all.addAll(actions(d));
        }
        CodeAction make = all.stream().filter(a -> a.getTitle().equals("Make 'run' async")).findFirst()
                .orElseThrow(() -> new AssertionError(all.stream().map(CodeAction::getTitle).toList() + " "
                        + h.client.latest.get(uri)));
        assertEquals(1, make.getEdit().getChanges().get(uri).size());
        assertEquals("async ", make.getEdit().getChanges().get(uri).get(0).getNewText());
        String fixed = apply(make);
        assertTrue(fixed.contains("async CompletionStage<String> run()"), fixed);
        assertFalse(fixed.contains("CompletableFuture<String> run()"), fixed);
    }

    @Test
    void noReturnTypeFixIsOfferedForACompletionStageReturnType() throws Exception {
        openFile("src/main/jasync/demo/Fix.jasync", """
                package demo;

                import java.util.concurrent.CompletionStage;

                public class Fix {
                    public async CompletionStage<?> m() {
                        return null;
                    }
                }
                """);
        List<CodeAction> offered = actions(diagnostic("JA1004"));
        assertTrue(offered.stream().noneMatch(a -> a.getTitle().startsWith("Change the return type")),
                offered.stream().map(CodeAction::getTitle).toList().toString());
    }

    // --- rename

    @Test
    void renameChangesDeclarationAndUses() throws Exception {
        open("        String other = val|ue;");
        var prepared = get(h.remote.getTextDocumentService().prepareRename(new PrepareRenameParams(id(),
                cursorPosition())));
        assertEquals("value", slice(prepared.getFirst()));
        var edit = get(h.remote.getTextDocumentService().rename(new RenameParams(id(), cursorPosition(), "result")));
        List<TextEdit> edits = edit.getChanges().get(uri);
        assertEquals(3, edits.size());
        assertTrue(edits.stream().allMatch(e -> e.getNewText().equals("result")));
    }

    @Test
    void renameOfAParameter() throws Exception {
        open("");
        cursor = text.indexOf("greet(String name)") + "greet(String na".length();
        var edit = get(h.remote.getTextDocumentService().rename(new RenameParams(id(), cursorPosition(), "who")));
        assertEquals(2, edit.getChanges().get(uri).size());
    }

    @Test
    void renameIsRefusedForOtherElementsAndBadNames() throws Exception {
        open("        String other = val|ue;");
        cursor = text.indexOf("counter") + 2;
        assertRefused(() -> h.remote.getTextDocumentService().prepareRename(new PrepareRenameParams(id(),
                cursorPosition())), "local variables and parameters");
        cursor = text.indexOf("other = value") + "other = ".length() + 1;
        assertRefused(() -> h.remote.getTextDocumentService().rename(new RenameParams(id(), cursorPosition(),
                "class")), "not a valid name");
        assertRefused(() -> h.remote.getTextDocumentService().rename(new RenameParams(id(), cursorPosition(),
                "list")), "already declared");
        assertRefused(() -> h.remote.getTextDocumentService().rename(new RenameParams(id(), cursorPosition(),
                "$x")), "not a valid name");
    }

    private void assertRefused(java.util.concurrent.Callable<java.util.concurrent.CompletableFuture<?>> call,
                               String message) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> call.call().get(60, TimeUnit.SECONDS));
        assertTrue(e.getCause() instanceof ResponseErrorException, String.valueOf(e.getCause()));
        assertTrue(e.getCause().getMessage().contains(message), e.getCause().getMessage());
    }
}

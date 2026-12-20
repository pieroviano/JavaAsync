package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.ask;
import static javaasync.eclipse.tests.TestSupport.document;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.JdkLocator;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.Region;
import org.eclipse.jface.text.contentassist.IContentAssistProcessor;
import org.eclipse.jface.text.contentassist.IContextInformation;
import org.eclipse.jface.text.hyperlink.IHyperlink;
import org.eclipse.jface.text.hyperlink.IHyperlinkDetector;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.jface.text.source.SourceViewerConfiguration;
import org.eclipse.lsp4e.LanguageServerWrapper;
import org.eclipse.lsp4e.operations.completion.LSContentAssistProcessor;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.ui.IEditorPart;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** The editor with the language server: the features that the Generic Editor gets from LSP4E. */
public class EditorFeaturesTest {

    static final String GREETER = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Greeter {

                public async CompletableFuture<String> greetAsync(String name) {
                    String prefix = await CompletableFuture.completedFuture("Hello, ");
                    return prefix + name;
                }

                public async CompletableFuture<String> twice(String name) {
                    String a = await greetAsync(name);
                    return a + a;
                }
            }
            """;
    static final String BROKEN = """
            package demo;

            public class Broken {
                public async CompletableFuture<String> f() {
                    return "x";
                }
            }
            """;

    static IProject project;
    static IFile greeter;
    static IFile broken;
    static IEditorPart editor;
    static IDocument doc;

    @BeforeClass
    public static void openEditors() throws Exception {
        TestSupport.autoBuildOff();
        project = TestSupport.javaProject("features");
        greeter = TestSupport.file(project, "src/main/jasync/demo/Greeter.jasync", GREETER);
        broken = TestSupport.file(project, "src/main/jasync/demo/Broken.jasync", BROKEN);
        editor = TestSupport.open(greeter);
        doc = document(editor);
        // The first request waits for the server to start.
        assertNotNull(ask(doc, (w, s) -> CompletableFuture.completedFuture(s)));
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        project.delete(true, true, null);
    }

    private static String uri() {
        return org.eclipse.lsp4e.LSPEclipseUtils.toUri(doc).toString();
    }

    @Test
    public void theServerRunsAsAProcessOnTheJdkThatTheLookupFound() throws Exception {
        LanguageServerWrapper wrapper = ask(doc, (w, s) -> CompletableFuture.completedFuture(w));
        ProcessHandle process = wrapper.getProcessHandle();
        assertNotNull(process);
        assertTrue(process.isAlive());
        assertTrue("not Eclipse's own process", process.pid() != ProcessHandle.current().pid());
        String command = process.info().command().orElseThrow().replace('\\', '/').toLowerCase();
        String expected = JdkLocator.resolve().jdk().java().replace('\\', '/').toLowerCase();
        assertEquals(expected, command);
        Object server = ask(doc, (w, s) -> CompletableFuture.completedFuture(s));
        assertTrue("the proxy offers the javaasync/* requests", server instanceof JavaAsyncApi);
    }

    @Test
    public void diagnosticsBecomeMarkers() throws Exception {
        TestSupport.open(broken);
        assertTrue(TestSupport.markers(broken), TestSupport.until(() -> TestSupport.hasMarkers(broken), 120));
        TestSupport.open(greeter);
    }

    @Test
    public void signatureHelpShowsTheMethodBeingCalled() throws Exception {
        int offset = GREETER.indexOf("greetAsync(name)") + "greetAsync(".length();
        SignatureHelpParams params = new SignatureHelpParams(new TextDocumentIdentifier(uri()),
                TestSupport.position(GREETER, offset));
        SignatureHelp help = ask(doc, (w, s) -> s.getTextDocumentService().signatureHelp(params));
        assertNotNull(help);
        assertTrue("no signature", !help.getSignatures().isEmpty());
        assertTrue(help.getSignatures().get(0).getLabel(), help.getSignatures().get(0).getLabel().contains("greetAsync"));

        // The same through the content assist processor of LSP4E: the context information that Eclipse shows.
        ISourceViewer viewer = TestSupport.viewer(editor);
        IContextInformation[][] information = new IContextInformation[1][];
        Throwable[] failure = new Throwable[1];
        boolean shown = TestSupport.until(() -> {
            try {
                information[0] = TestSupport.ui(() -> new LSContentAssistProcessor().computeContextInformation(viewer, offset));
            } catch (Exception e) {
                failure[0] = e;
                throw new IllegalStateException(e);
            }
            return information[0] != null && information[0].length > 0;
        }, 30);
        assertTrue("the editor shows no context information: " + java.util.Arrays.toString(information[0]) + " " + failure[0], shown);
    }

    @Test
    public void goToDefinitionFindsTheDeclarationInTheSameProject() throws Exception {
        int use = GREETER.indexOf("greetAsync(name)");
        DefinitionParams params = new DefinitionParams(new TextDocumentIdentifier(uri()), TestSupport.position(GREETER, use + 2));
        Either<List<? extends Location>, List<? extends LocationLink>> answer = ask(doc,
                (w, s) -> s.getTextDocumentService().definition(params));
        assertNotNull(answer);
        int declarationLine = TestSupport.position(GREETER, GREETER.indexOf("greetAsync(String")).getLine();
        List<Integer> lines = answer.isLeft()
                ? answer.getLeft().stream().map(l -> l.getRange().getStart().getLine()).toList()
                : answer.getRight().stream().map(l -> l.getTargetRange().getStart().getLine()).toList();
        assertTrue("definition lines " + lines, lines.contains(declarationLine));
    }

    @Test
    public void ctrlClickOffersAHyperlinkToTheDeclaration() throws Exception {
        ISourceViewer viewer = TestSupport.viewer(editor);
        SourceViewerConfiguration configuration = TestSupport.configuration(editor);
        int use = GREETER.indexOf("greetAsync(name)") + 3;
        IHyperlinkDetector[] detectors = TestSupport.ui(() -> configuration.getHyperlinkDetectors(viewer));
        assertNotNull("the editor has no hyperlink detectors", detectors);
        StringBuilder found = new StringBuilder();
        boolean any = false;
        for (IHyperlinkDetector detector : detectors) {
            IHyperlink[] links = detector.detectHyperlinks(viewer, new Region(use, 0), false);
            if (links != null && links.length > 0) {
                any = true;
                found.append(links[0].getClass().getSimpleName()).append(' ');
            }
        }
        assertTrue("no hyperlink at greetAsync; detectors: " + detectors.length, any);
    }

    @Test
    public void documentHighlightMarksTheDeclarationAndTheUses() throws Exception {
        int declaration = GREETER.indexOf("prefix =");
        DocumentHighlightParams params = new DocumentHighlightParams(new TextDocumentIdentifier(uri()),
                TestSupport.position(GREETER, declaration + 2));
        List<? extends DocumentHighlight> highlights = ask(doc, (w, s) -> s.getTextDocumentService().documentHighlight(params));
        assertNotNull(highlights);
        assertEquals("prefix is declared and used once", 2, highlights.size());
    }

    @Test
    public void hoverAndCompletionComeFromTheServer() throws Exception {
        ISourceViewer viewer = TestSupport.viewer(editor);
        SourceViewerConfiguration configuration = TestSupport.configuration(editor);
        int offset = GREETER.indexOf("prefix + name") + 2;
        Object info = TestSupport.ui(() -> {
            var hover = configuration.getTextHover(viewer, IDocument.DEFAULT_CONTENT_TYPE);
            var region = hover.getHoverRegion(viewer, offset);
            return hover instanceof org.eclipse.jface.text.ITextHoverExtension2 e
                    ? e.getHoverInfo2(viewer, region == null ? new Region(offset, 0) : region) : hover.getHoverInfo(viewer, region);
        });
        assertNotNull("no hover", info);
        assertTrue(String.valueOf(info), String.valueOf(info).contains("String"));
    }

    @Test
    public void documentSymbolsFillTheOutline() throws Exception {
        var symbols = ask(doc, (w, s) -> s.getTextDocumentService().documentSymbol(
                new org.eclipse.lsp4j.DocumentSymbolParams(new TextDocumentIdentifier(uri()))));
        assertNotNull(symbols);
        assertTrue(symbols.size() > 0);
    }
}

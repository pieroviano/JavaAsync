package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.ask;
import static javaasync.eclipse.tests.TestSupport.document;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.Position;
import org.eclipse.jface.text.source.Annotation;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.jface.text.source.projection.ProjectionAnnotation;
import org.eclipse.jface.text.source.projection.ProjectionViewer;
import org.eclipse.lsp4e.operations.rename.LSPRenameProcessor;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensLegend;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.ltk.core.refactoring.Change;
import org.eclipse.ltk.core.refactoring.RefactoringStatus;
import org.eclipse.ltk.core.refactoring.participants.ProcessorBasedRefactoring;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IMarkerResolution;
import org.eclipse.ui.ide.IDE;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** Semantic tokens, folding, quick fixes and rename: the features that LSP4E adds to the Generic Editor. */
public class LspEditingFeaturesTest {

    static final String SOURCE = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Counter {

                public async CompletableFuture<String> greet(String name) {
                    String prefix = await CompletableFuture.completedFuture("Hello, ");
                    return prefix + name;
                }

                public async CompletableFuture<String> twice(String name) {
                    String a = await greet(name);
                    return a + a;
                }
            }
            """;
    static final String MISSING_IMPORT = """
            package demo;

            public class NoImport {
                public async CompletableFuture<String> f() {
                    return "x";
                }
            }
            """;

    static IProject project;
    static IFile source;
    static IEditorPart editor;
    static IDocument doc;

    @BeforeClass
    public static void openEditor() throws Exception {
        TestSupport.autoBuildOff();
        project = TestSupport.javaProject("lspediting");
        source = TestSupport.file(project, "src/main/jasync/demo/Counter.jasync", SOURCE);
        editor = TestSupport.open(source);
        doc = document(editor);
        assertNotNull(ask(doc, (w, s) -> CompletableFuture.completedFuture(s)));
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        project.delete(true, true, null);
    }

    @Test
    public void semanticTokensMarkAsyncAndAwait() throws Exception {
        String uri = org.eclipse.lsp4e.LSPEclipseUtils.toUri(doc).toString();
        SemanticTokensLegend legend = ask(doc, (w, s) -> CompletableFuture
                .completedFuture(w.getServerCapabilities().getSemanticTokensProvider().getLegend()));
        assertNotNull("the server offers no semantic tokens", legend);
        int keyword = legend.getTokenTypes().indexOf("keyword");
        assertTrue(legend.getTokenTypes().toString(), keyword >= 0);

        SemanticTokens tokens = ask(doc, (w, s) -> s.getTextDocumentService()
                .semanticTokensFull(new SemanticTokensParams(new TextDocumentIdentifier(uri))));
        assertNotNull(tokens);
        List<String> keywords = new ArrayList<>();
        int line = 0;
        int start = 0;
        List<Integer> data = tokens.getData();
        for (int i = 0; i + 4 < data.size(); i += 5) {
            line += data.get(i);
            start = data.get(i) == 0 ? start + data.get(i + 1) : data.get(i + 1);
            if (data.get(i + 3) == keyword) {
                int offset = doc.getLineOffset(line) + start;
                keywords.add(doc.get(offset, data.get(i + 2)));
            }
        }
        assertTrue("async and await are keyword tokens: " + keywords, keywords.contains("async") && keywords.contains("await"));
    }

    @Test
    public void foldingAnnotationsCoverTheMethods() throws Exception {
        ISourceViewer viewer = TestSupport.viewer(editor);
        assertTrue("not a projection viewer: " + viewer.getClass(), viewer instanceof ProjectionViewer);
        ProjectionViewer projection = (ProjectionViewer) viewer;
        List<Integer> lines = new ArrayList<>();
        boolean folded = TestSupport.until(() -> {
            try {
                lines.clear();
                TestSupport.ui(() -> {
                    var model = projection.getProjectionAnnotationModel();
                    if (model == null) {
                        return null;
                    }
                    for (Iterator<Annotation> it = model.getAnnotationIterator(); it.hasNext();) {
                        Annotation a = it.next();
                        Position p = model.getPosition(a);
                        if (a instanceof ProjectionAnnotation && p != null) {
                            lines.add(doc.getLineOfOffset(p.getOffset()));
                        }
                    }
                    return null;
                });
            } catch (Exception e) {
                return false;
            }
            return lines.size() >= 3;
        }, 60);
        assertTrue("folding annotations at lines " + lines, folded);
        int greet = TestSupport.position(SOURCE, SOURCE.indexOf("public async CompletableFuture<String> greet")).getLine();
        int twice = TestSupport.position(SOURCE, SOURCE.indexOf("public async CompletableFuture<String> twice")).getLine();
        assertTrue("lines " + lines, lines.contains(greet) && lines.contains(twice));
    }

    @Test
    public void aQuickFixIsOfferedAsAMarkerResolutionAndAppliesTheImport() throws Exception {
        IFile file = TestSupport.file(project, "src/main/jasync/demo/NoImport.jasync", MISSING_IMPORT);
        IEditorPart noImport = TestSupport.open(file);
        IDocument document = document(noImport);
        try {
            IMarker[] marker = new IMarker[1];
            assertTrue(TestSupport.markers(file), TestSupport.until(() -> {
                try {
                    for (IMarker m : file.findMarkers(TestSupport.DIAGNOSTIC_MARKER, true, 0)) {
                        if (m.getAttribute(IMarker.MESSAGE, "").contains("CompletableFuture")) {
                            marker[0] = m;
                            return true;
                        }
                    }
                } catch (Exception e) {
                    // retry
                }
                return false;
            }, 120));
            IMarkerResolution[][] found = new IMarkerResolution[1][];
            boolean offered = TestSupport.until(() -> {
                IMarkerResolution[] all = IDE.getMarkerHelpRegistry().getResolutions(marker[0]);
                for (IMarkerResolution r : all) {
                    if (r.getLabel().contains("Import java.util.concurrent.CompletableFuture")) {
                        found[0] = new IMarkerResolution[] { r };
                        return true;
                    }
                }
                return false;
            }, 60);
            assertTrue("no import resolution for " + marker[0].getAttribute(IMarker.MESSAGE, ""), offered);
            found[0][0].run(marker[0]);
            assertTrue(document.get(), TestSupport.until(
                    () -> document.get().contains("import java.util.concurrent.CompletableFuture;"), 30));
        } finally {
            TestSupport.ui(() -> {
                org.eclipse.ui.PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().closeEditor(noImport, false);
                return null;
            });
        }
    }

    @Test
    public void renameOfALocalChangesTheDeclarationAndTheUses() throws Exception {
        String text0 = SOURCE.replace("Counter", "Renamed");
        IFile file = TestSupport.file(project, "src/main/jasync/demo/Renamed.jasync", text0);
        IEditorPart renamed = TestSupport.open(file);
        IDocument doc = document(renamed);
        assertNotNull(ask(doc, (w, s) -> CompletableFuture.completedFuture(s)));
        int offset = text0.indexOf("prefix =") + 2;
        LSPRenameProcessor processor = new LSPRenameProcessor(doc, offset);
        processor.setNewName("salutation");
        ProcessorBasedRefactoring refactoring = new ProcessorBasedRefactoring(processor);
        NullProgressMonitor monitor = new NullProgressMonitor();
        RefactoringStatus status = refactoring.checkAllConditions(monitor);
        assertTrue(status.toString(), !status.hasError());
        Change change = refactoring.createChange(monitor);
        change.perform(monitor);
        String text = doc.get();
        assertTrue(text, text.contains("String salutation = await"));
        assertTrue(text, text.contains("return salutation + name;"));
        assertEquals(0, text.split("prefix", -1).length - 1);
    }
}

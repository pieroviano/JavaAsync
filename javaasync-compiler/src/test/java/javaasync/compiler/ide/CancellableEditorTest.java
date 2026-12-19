package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The editor features in an {@code async(cancellable)} method. */
class CancellableEditorTest {

    private static final String URI = "file:///proj/src/demo/Cancel.jasync";

    private final Workspace workspace = new Workspace();

    @AfterEach
    void close() {
        workspace.close();
    }

    private static String source(String statement) {
        return """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Cancel {
                    CompletableFuture<String> load(String s) {
                        return CompletableFuture.completedFuture(s);
                    }

                    public async(cancellable) CompletableFuture<String> run() {
                        %s
                        return "x";
                    }
                }
                """.formatted(statement);
    }

    @Test
    void validCodeHasNoProblemsAndAwaitResolves() {
        String text = source("String s = await load(\"a\");");
        workspace.setDocument(URI, text);
        Analysis a = workspace.analyze(URI);
        assertEquals(List.of(), a.problems());
        assertEquals("java.lang.String", a.awaitAt(text.indexOf("await") + 1).orElseThrow().resultType());
    }

    @Test
    void aJavacErrorIsMappedToTheRightRange() {
        String text = source("int n = \"no\";");
        workspace.setDocument(URI, text);
        Analysis a = workspace.analyze(URI);
        assertEquals(1, a.problems().size(), a.problems().toString());
        int start = text.indexOf("\"no\"");
        var range = a.problems().get(0).range();
        assertTrue(range.start() >= start - 1 && range.start() <= start + 1, a.problems().toString());
    }

    @Test
    void asyncAndCancellableAreKeywords() {
        String text = source("String s = await load(\"a\");");
        workspace.setDocument(URI, text);
        List<String> keywords = workspace.analyze(URI).semanticTokens().stream()
                .filter(t -> t.type().equals("keyword"))
                .map(t -> text.substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.contains("async"), keywords.toString());
        assertTrue(keywords.contains("cancellable"), keywords.toString());
    }
}

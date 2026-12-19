package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The editor features in an {@code async(cancellable)} lambda. */
class CancellableLambdaEditorTest {

    private static final String URI = "file:///proj/src/demo/CancelLambdas.jasync";

    private final Workspace workspace = new Workspace();

    @AfterEach
    void close() {
        workspace.close();
    }

    private static String source(String body) {
        return """
                package demo;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Flow;
                import java.util.function.BiFunction;
                import java.util.function.Function;
                import java.util.function.Supplier;

                public class CancelLambdas {
                    CompletableFuture<String> load(String s) {
                        return CompletableFuture.completedFuture(s);
                    }

                    void use() {
                        %s
                    }
                }
                """.formatted(body);
    }

    private static List<String> keywords(String text, Analysis a) {
        return a.semanticTokens().stream().filter(t -> t.type().equals("keyword"))
                .map(t -> text.substring(t.range().start(), t.range().end())).toList();
    }

    private static List<String> codes(Analysis a) {
        return a.problems().stream().map(p -> p.diagnostic().code().id()).toList();
    }

    @Test
    void everyFormHasNoProblemsAndAwaitResolves() {
        for (String lambda : List.of(
                "Function<String, CompletableFuture<String>> f = async(cancellable) x -> { return await load(x); };",
                "BiFunction<String, String, CompletableFuture<String>> f = async(cancellable) (a, b) -> await load(a);",
                "Supplier<CompletableFuture<String>> f = async(cancellable) () -> await load(\"a\");",
                "Function<String, CompletableFuture<String>> f = async(cancellable) (String s) -> await load(s);")) {
            String text = source(lambda);
            workspace.setDocument(URI, text);
            Analysis a = workspace.analyze(URI);
            assertEquals(List.of(), a.problems(), lambda);
            assertEquals("java.lang.String", a.awaitAt(text.indexOf("await") + 1).orElseThrow().resultType(), lambda);
        }
    }

    @Test
    void asyncAndCancellableAreKeywords() {
        String text = source("Supplier<CompletableFuture<String>> f = async(cancellable) () -> await load(\"a\");");
        workspace.setDocument(URI, text);
        List<String> keywords = keywords(text, workspace.analyze(URI));
        assertTrue(keywords.contains("async"), keywords.toString());
        assertTrue(keywords.contains("cancellable"), keywords.toString());
        assertTrue(keywords.contains("await"), keywords.toString());
    }

    @Test
    void aParameterNamedCancellableIsNotAKeyword() {
        String text = source("Function<String, CompletableFuture<String>> f = async (cancellable) -> await load(cancellable);");
        workspace.setDocument(URI, text);
        Analysis a = workspace.analyze(URI);
        assertEquals(List.of(), a.problems());
        assertEquals(List.of("async", "await"), keywords(text, a));
    }

    @Test
    void aJavacErrorInTheBodyIsMappedToTheRightRange() {
        String text = source("Supplier<CompletableFuture<String>> f = async(cancellable) () -> { int n = \"no\"; return \"x\"; };");
        workspace.setDocument(URI, text);
        Analysis a = workspace.analyze(URI);
        assertEquals(1, a.problems().size(), a.problems().toString());
        int start = text.indexOf("\"no\"");
        var range = a.problems().get(0).range();
        assertTrue(range.start() >= start - 1 && range.start() <= start + 1, a.problems().toString());
    }

    @Test
    void anUnknownOptionIsReported() {
        String text = source("Supplier<CompletableFuture<String>> f = async(fast) () -> \"x\";");
        workspace.setDocument(URI, text);
        Analysis a = workspace.analyze(URI);
        assertEquals(List.of("JA1014"), codes(a), a.problems().toString());
        var range = a.problems().get(0).range();
        assertEquals("fast", text.substring(range.start(), range.end()));
    }

    @Test
    void aStreamLambdaCannotBeCancellable() {
        for (String body : List.of("{ yield return \"x\"; }", "{ }")) {
            String text = source("Supplier<Flow.Publisher<String>> s = async(cancellable) () -> " + body + ";");
            workspace.setDocument(URI, text);
            Analysis a = workspace.analyze(URI);
            assertEquals(List.of("JA1018"), codes(a), body + ": " + a.problems());
            var range = a.problems().get(0).range();
            assertEquals("async", text.substring(range.start(), range.end()));
        }
    }
}

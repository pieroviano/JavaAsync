package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The editor features for {@code for (await T x : source)}. */
class AwaitForEditorTest {

    private static final String URI = "file:///proj/src/demo/Streams.jasync";

    private final Workspace workspace = new Workspace();

    @AfterEach
    void close() {
        workspace.close();
    }

    private static String source(String loop) {
        return """
                package demo;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Flow;

                public class Streams {
                    public async CompletableFuture<Integer> sum(Flow.Publisher<Integer> numbers, Flow.Publisher<? extends Number> wide) {
                        int total = 0;
                        %s
                        return total;
                    }
                }
                """.formatted(loop);
    }

    @Test
    void validLoopHasNoProblemsAndTheVariableHasTheElementType() {
        String text = source("for (await Integer n : numbers) { total += n; }");
        workspace.setDocument(URI, text);
        Analysis a = workspace.analyze(URI);
        assertEquals(List.of(), a.problems());
        var element = a.elementAt(text.indexOf("n;") ).orElseThrow();
        assertTrue(element.description().contains("Integer"), element.description());
    }

    @Test
    void hoverOnAwaitShowsThePublisherAndItsElementType() {
        String text = source("for (await var n : numbers) { total += n; }");
        workspace.setDocument(URI, text);
        AwaitInfo info = workspace.analyze(URI).awaitAt(text.indexOf("await") + 2).orElseThrow();
        assertEquals("java.util.concurrent.Flow.Publisher<java.lang.Integer>", info.operandType());
        assertEquals("java.lang.Integer", info.resultType());
        assertEquals("await", text.substring(info.range().start(), info.range().end()));
    }

    @Test
    void hoverOnAwaitOverAWildcardPublisher() {
        String text = source("for (await Number n : wide) { total += n.intValue(); }");
        workspace.setDocument(URI, text);
        AwaitInfo info = workspace.analyze(URI).awaitAt(text.indexOf("await")).orElseThrow();
        assertEquals("java.lang.Number", info.resultType());
    }

    @Test
    void awaitOfTheLoopIsAKeywordToken() {
        String text = source("for (await Integer n : numbers) { total += n; }");
        workspace.setDocument(URI, text);
        List<String> keywords = workspace.analyze(URI).semanticTokens().stream()
                .filter(t -> t.type().equals("keyword"))
                .map(t -> text.substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.contains("await"), keywords.toString());
        assertTrue(keywords.contains("async"), keywords.toString());
    }

    @Test
    void aWrongSourceIsReportedAtTheSourceWithItsOwnCode() {
        String text = source("for (await Integer n : \"text\") { }");
        workspace.setDocument(URI, text);
        List<Problem> problems = workspace.analyze(URI).problems();
        assertEquals(1, problems.size(), problems.toString());
        assertEquals("JA1016", problems.get(0).diagnostic().code().id());
        assertEquals("\"text\"", text.substring(problems.get(0).range().start(), problems.get(0).range().end()));
    }

    @Test
    void anErrorInTheBodyIsReportedWhereItIs() {
        String text = source("for (await Integer n : numbers) { String s = n; }");
        workspace.setDocument(URI, text);
        List<Problem> problems = workspace.analyze(URI).problems();
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).range().start() >= text.indexOf("String s"));
    }
}

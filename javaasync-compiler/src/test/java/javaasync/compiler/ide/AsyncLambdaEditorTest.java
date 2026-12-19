package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The editor features inside async lambdas: diagnostics, hover on await, completion, tokens and generation. */
class AsyncLambdaEditorTest {

    private static final String URI = "file:///proj/src/demo/Lambdas.jasync";

    private final Workspace workspace = new Workspace();

    @AfterEach
    void close() {
        workspace.close();
    }

    /** A class whose method body is {@code body}; the marker {@code |} is removed and gives the offset. */
    private record Marked(String text, int offset) {
        static Marked of(String body) {
            String text = """
                    package demo;

                    import java.util.List;
                    import java.util.concurrent.CompletableFuture;
                    import java.util.function.Supplier;

                    public class Lambdas {
                        CompletableFuture<String> load(String s) {
                            return CompletableFuture.completedFuture(s);
                        }

                        void plain(List<String> list) {
                    %s
                        }
                    }
                    """.formatted(body);
            int offset = text.indexOf('|');
            return new Marked(offset < 0 ? text : text.substring(0, offset) + text.substring(offset + 1), offset);
        }
    }

    private Marked open(String body) {
        Marked m = Marked.of(body);
        workspace.setDocument(URI, m.text());
        return m;
    }

    private static Set<String> names(Completions c) {
        return c.candidates().stream().map(Completions.Candidate::name).collect(Collectors.toSet());
    }

    @Test
    void anAsyncLambdaInAPlainMethodHasNoProblems() {
        open("""
                        Supplier<CompletableFuture<String>> s = async () -> await load("a") + "b";
                        Supplier<CompletableFuture<Void>> t = async () -> {
                            String x = await load("c");
                            return;
                        };
                """);
        assertEquals(List.of(), workspace.analyze(URI).problems());
    }

    @Test
    void awaitInAnOrdinaryLambdaIsReportedAndAwaitInAnAsyncLambdaIsNot() {
        open("""
                        Supplier<CompletableFuture<Void>> t = async () -> {
                            Runnable r = () -> { await load("a"); };
                            await load("c");
                            return null;
                        };
                """);
        List<String> codes = workspace.analyze(URI).problems().stream().map(p -> p.diagnostic().code().id()).toList();
        assertEquals(List.of("JA1009"), codes);
    }

    @Test
    void errorsInsideAnAsyncLambdaAreReportedAtTheirPosition() {
        Marked m = open("""
                        Supplier<CompletableFuture<Integer>> t = async () -> {
                            int x = await load("c");
                            return 1;
                        };
                """);
        Analysis a = workspace.analyze(URI);
        assertEquals(1, a.problems().size(), a.problems().toString());
        assertEquals(DiagnosticCodeIds.JAVA, a.problems().get(0).diagnostic().code().id());
        int line = m.text().substring(0, m.text().indexOf("int x")).split("\n", -1).length;
        assertEquals(line, a.problems().get(0).diagnostic().line());
    }

    @Test
    void awaitInfoAndTokensInAnAsyncLambda() {
        Marked m = open("""
                        Supplier<CompletableFuture<String>> s = async () -> aw|ait load("a");
                """);
        Analysis a = workspace.analyze(URI);
        AwaitInfo info = a.awaitAt(m.offset()).orElseThrow();
        assertEquals("java.lang.String", info.resultType());
        List<String> keywords = a.semanticTokens().stream().filter(t -> t.type().equals("keyword"))
                .map(t -> m.text().substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.contains("async"), keywords.toString());
        assertTrue(keywords.contains("await"), keywords.toString());
    }

    @Test
    void awaitIsOfferedInAnAsyncLambdaBodyOnly() {
        Marked inAsync = open("""
                        Supplier<CompletableFuture<String>> s = async () -> {
                            |
                            return "a";
                        };
                """);
        assertTrue(names(workspace.complete(URI, inAsync.offset()).orElseThrow()).contains("await"));
        Marked inOrdinary = open("""
                        Runnable r = () -> {
                            |
                        };
                """);
        assertFalse(names(workspace.complete(URI, inOrdinary.offset()).orElseThrow()).contains("await"));
        Marked outside = open("""
                        Supplier<CompletableFuture<String>> s = async () -> "a";
                        |
                """);
        assertFalse(names(workspace.complete(URI, outside.offset()).orElseThrow()).contains("await"));
    }

    @Test
    void membersAfterDotOfAnAwaitedValueInAnAsyncLambda() {
        Marked m = open("""
                        Supplier<CompletableFuture<Integer>> s = async () -> (await load("a")).|;
                """);
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).contains("length"), names(c).toString());
    }

    @Test
    void aBrokenAsyncLambdaDoesNotHideTheRestOfTheFile() {
        open("""
                        Supplier<CompletableFuture<Integer>> s = async () -> { int x = ; return 1; };
                        String other = "a";
                        other.|
                """);
        Analysis a = workspace.analyze(URI);
        assertFalse(a.problems().isEmpty());
        assertTrue(a.failure().isEmpty(), a.failure().toString());
    }

    @Test
    void generateWritesTheLambdaAsAStateMachine() {
        open("""
                        Supplier<CompletableFuture<String>> s = async () -> await load("a") + "b";
                """);
        Generated g = workspace.generate(URI);
        assertEquals(List.of(), g.diagnostics());
        String java = g.javaSource().orElseThrow();
        assertTrue(java.contains("state machine for an async lambda"), java);
        assertEquals(java.split("\n").length, g.sourceMap().orElseThrow().generatedLineCount());
    }

    @Test
    void aWrongTargetThatJavacAcceptsIsReportedInTheEditor() {
        open("""
                        Supplier<Object> s = async () -> 1;
                """);
        List<String> codes = workspace.analyze(URI).problems().stream().map(p -> p.diagnostic().code().id()).toList();
        assertEquals(List.of("JA1013"), codes);
    }

    @Test
    void aCompletionStageTargetAndMethodAreAcceptedInTheEditor() {
        open("""
                        java.util.function.Function<String, java.util.concurrent.CompletionStage<String>> f =
                                async x -> await load(x) + "b";
                        java.util.function.Supplier<java.util.concurrent.CompletionStage<Object>> o = async () -> 1;
                """);
        assertEquals(List.of(), workspace.analyze(URI).problems().stream().map(p -> p.diagnostic().code().id()).toList());
        Generated g = workspace.generate(URI);
        assertEquals(List.of(), g.diagnostics());
        assertTrue(g.javaSource().orElseThrow().contains("state machine for an async lambda"));
    }

    /** The identifiers of the codes that the tests compare with. */
    private static final class DiagnosticCodeIds {
        static final String JAVA = "JA0002";
    }
}

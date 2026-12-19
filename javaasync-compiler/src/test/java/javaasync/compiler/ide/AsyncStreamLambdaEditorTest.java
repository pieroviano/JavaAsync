package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The editor features for async lambdas that produce streams. */
class AsyncStreamLambdaEditorTest {

    private static final String URI = "file:///proj/src/demo/Lambdas.jasync";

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
                import java.util.function.Function;
                import java.util.function.Supplier;

                public class Lambdas {
                    CompletableFuture<String> load(int i) {
                        return CompletableFuture.completedFuture("v" + i);
                    }

                    void use() {
                        %s
                    }
                }
                """.formatted(body);
    }

    @Test
    void aValidStreamLambdaHasNoProblemsAndTypesInsideItAreKnown() {
        String text = source("""
                Function<Integer, Flow.Publisher<String>> f = async count -> {
                            for (int i = 0; i < count; i++) {
                                String v = await load(i);
                                yield return v.toUpperCase();
                            }
                        };""");
        workspace.setDocument(URI, text);

        Analysis a = workspace.analyze(URI);

        assertEquals(List.of(), a.problems());
        var element = a.elementAt(text.indexOf("toUpperCase") + 2).orElseThrow();
        assertTrue(element.description().contains("toUpperCase"), element.description());
        var await = a.awaitAt(text.indexOf("await") + 1).orElseThrow();
        assertEquals("java.lang.String", await.resultType());
    }

    @Test
    void awaitHoverInAStreamLambdaShowsTheAwaitedType() {
        String text = source("""
                Supplier<Flow.Publisher<Integer>> s = async () -> {
                            yield return (await load(1)).length();
                        };""");
        workspace.setDocument(URI, text);

        Analysis a = workspace.analyze(URI);

        assertEquals(List.of(), a.problems());
        assertEquals("java.lang.String", a.awaitAt(text.indexOf("await") + 1).orElseThrow().resultType());
    }

    @Test
    void yieldReturnAndAsyncAreKeywordTokens() {
        String text = source("Supplier<Flow.Publisher<String>> s = async () -> { yield return \"x\"; };");
        workspace.setDocument(URI, text);

        var tokens = workspace.analyze(URI).semanticTokens();

        List<String> keywords = tokens.stream().filter(t -> t.type().equals("keyword"))
                .map(t -> text.substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.containsAll(List.of("async", "yield", "return")), keywords.toString());
    }

    @Test
    void aWrongItemTypeIsReportedAtTheItem() {
        String text = source("Supplier<Flow.Publisher<String>> s = async () -> { yield return 42; };");
        workspace.setDocument(URI, text);

        List<Problem> problems = workspace.analyze(URI).problems();

        assertEquals(1, problems.size(), problems.toString());
        assertEquals("JA0002", problems.get(0).diagnostic().code().id());
        assertEquals("42", text.substring(problems.get(0).range().start(), problems.get(0).range().end()));
    }

    @Test
    void anExpressionBodyAndAReturnValueAreReportedWithTheirCodes() {
        String text = source("Supplier<Flow.Publisher<String>> s = async () -> \"x\";");
        workspace.setDocument(URI, text);
        List<Problem> problems = workspace.analyze(URI).problems();
        assertEquals(List.of("JA1019"), problems.stream().map(p -> p.diagnostic().code().id()).toList(),
                problems.toString());
        assertEquals("async", text.substring(problems.get(0).range().start(), problems.get(0).range().end()));

        String returning = source("Supplier<Flow.Publisher<String>> s = async () -> { return \"x\"; };");
        workspace.setDocument(URI, returning);
        problems = workspace.analyze(URI).problems();
        assertEquals(List.of("JA1007"), problems.stream().map(p -> p.diagnostic().code().id()).toList(),
                problems.toString());
        assertEquals("return", returning.substring(problems.get(0).range().start(), problems.get(0).range().end()));

        String withYield = source("Supplier<Flow.Publisher<String>> s = async () -> { yield return \"a\"; return \"x\"; };");
        workspace.setDocument(URI, withYield);
        problems = workspace.analyze(URI).problems();
        assertEquals(List.of("JA1007"), problems.stream().map(p -> p.diagnostic().code().id()).toList(),
                problems.toString());
    }

    @Test
    void aWrongTargetIsReportedAtTheAsyncKeyword() {
        for (String target : List.of("Supplier<CompletableFuture<String>>", "Supplier<String>", "Runnable")) {
            String text = source(target + " s = async () -> { yield return \"x\"; };");
            workspace.setDocument(URI, text);

            List<Problem> problems = workspace.analyze(URI).problems();

            assertEquals(List.of("JA1013"), problems.stream().map(p -> p.diagnostic().code().id()).toList(),
                    target + ": " + problems);
            assertEquals("async", text.substring(problems.get(0).range().start(), problems.get(0).range().end()));
        }
    }

    @Test
    void anUnfinishedYieldReturnDoesNotBreakTheAnalysis() {
        String text = source("Supplier<Flow.Publisher<String>> s = async () -> { yield return ");
        workspace.setDocument(URI, text);

        Analysis a = workspace.analyze(URI);

        assertTrue(a.hasErrors());
        assertTrue(a.failure().isEmpty(), a.failure().toString());
    }

    @Test
    void completionInsideAStreamLambdaOffersTheMembersOfTheItem() {
        String text = source("Supplier<Flow.Publisher<String>> s = async () -> {\n"
                + "            String t = \"x\";\n            yield return t.|;\n        };");
        int offset = text.indexOf('|');
        workspace.setDocument(URI, text.replace("|", ""));

        var completions = workspace.complete(URI, offset).orElseThrow();

        assertTrue(completions.candidates().stream().anyMatch(c -> c.name().equals("length")),
                completions.candidates().toString());
    }

    @Test
    void generateWritesTheStreamLambdaWithALineMap() {
        String text = source("""
                Supplier<Flow.Publisher<String>> s = async () -> {
                            yield return "a";
                            yield return await load(1);
                        };""");
        workspace.setDocument(URI, text);

        Generated g = workspace.generate(URI);

        assertEquals(List.of(), g.diagnostics());
        String java = g.javaSource().orElseThrow();
        assertTrue(java.contains("return $subscriber -> {"), java);
        var map = g.sourceMap().orElseThrow();
        assertEquals(java.split("\n").length, map.generatedLineCount());
        String[] lines = java.split("\n");
        int emitLine = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("// yield return, line")) {
                emitLine = i + 1;
                break;
            }
        }
        assertTrue(emitLine > 0, java);
        int yieldSourceLine = text.substring(0, text.indexOf("yield return \"a\"")).split("\n", -1).length;
        assertEquals(yieldSourceLine, map.sourceLine(emitLine));
    }
}

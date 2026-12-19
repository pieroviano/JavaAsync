package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The editor features for {@code async Flow.Publisher<T>} methods and {@code yield return}. */
class AsyncStreamEditorTest {

    private static final String URI = "file:///proj/src/demo/Producers.jasync";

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

                public class Producers {
                    CompletableFuture<String> load(int i) {
                        return CompletableFuture.completedFuture("v" + i);
                    }

                    public async Flow.Publisher<String> values(int count) {
                        %s
                    }

                    void use() {
                        Flow.Publisher<String> p = values(3);
                    }
                }
                """.formatted(body);
    }

    @Test
    void aValidStreamHasNoProblemsAndTypesInsideItAreKnown() {
        String text = source("""
                for (int i = 0; i < count; i++) {
                            String v = await load(i);
                            yield return v.toUpperCase();
                        }""");
        workspace.setDocument(URI, text);

        Analysis a = workspace.analyze(URI);

        assertEquals(List.of(), a.problems());
        var element = a.elementAt(text.indexOf("toUpperCase") + 2).orElseThrow();
        assertTrue(element.description().contains("toUpperCase"), element.description());
        var await = a.awaitAt(text.indexOf("await") + 1).orElseThrow();
        assertEquals("java.lang.String", await.resultType());
    }

    @Test
    void yieldReturnAndAsyncAreKeywordTokensAndTheMethodIsMarkedAsyncAtItsCalls() {
        String text = source("yield return \"x\";");
        workspace.setDocument(URI, text);

        var tokens = workspace.analyze(URI).semanticTokens();

        List<String> keywords = tokens.stream().filter(t -> t.type().equals("keyword"))
                .map(t -> text.substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.containsAll(List.of("async", "yield", "return")), keywords.toString());
        int call = text.indexOf("values(3)");
        assertTrue(tokens.stream().anyMatch(t -> t.range().start() == call && t.modifiers().contains("async")),
                tokens.toString());
    }

    @Test
    void aWrongItemTypeIsReportedAtTheItem() {
        String text = source("yield return 42;");
        workspace.setDocument(URI, text);

        List<Problem> problems = workspace.analyze(URI).problems();

        assertEquals(1, problems.size(), problems.toString());
        assertEquals("JA0002", problems.get(0).diagnostic().code().id());
        assertEquals("42", text.substring(problems.get(0).range().start(), problems.get(0).range().end()));
    }

    @Test
    void returningAValueAndYieldReturnOutsideAStreamAreReportedWithTheirCodes() {
        String text = source("return \"x\";");
        workspace.setDocument(URI, text);
        List<Problem> problems = workspace.analyze(URI).problems();
        assertEquals(List.of("JA1007"), problems.stream().map(p -> p.diagnostic().code().id()).toList());
        assertEquals("return", text.substring(problems.get(0).range().start(), problems.get(0).range().end()));

        String outside = text.replace("return \"x\";", "").replace("void use() {", "void use() {\n        yield return 1;");
        workspace.setDocument(URI, outside);
        problems = workspace.analyze(URI).problems();
        assertEquals(List.of("JA1017"), problems.stream().map(p -> p.diagnostic().code().id()).toList());
        assertEquals("yield", outside.substring(problems.get(0).range().start(), problems.get(0).range().end()));
    }

    @Test
    void anUnfinishedYieldReturnDoesNotBreakTheAnalysis() {
        String text = source("yield return ");
        workspace.setDocument(URI, text);

        Analysis a = workspace.analyze(URI);

        assertTrue(a.hasErrors());
        assertTrue(a.failure().isEmpty(), a.failure().toString());
    }

    @Test
    void completionInsideAStreamBodyOffersTheMembersOfTheItem() {
        String text = source("String s = \"x\";\n        yield return s.|;");
        int offset = text.indexOf('|');
        workspace.setDocument(URI, text.replace("|", ""));

        var completions = workspace.complete(URI, offset).orElseThrow();

        assertTrue(completions.candidates().stream().anyMatch(c -> c.name().equals("length")),
                completions.candidates().toString());
    }

    @Test
    void generateWritesTheStreamWithALineMap() {
        String text = source("yield return \"a\";\n        yield return await load(1);");
        workspace.setDocument(URI, text);

        Generated g = workspace.generate(URI);

        assertEquals(List.of(), g.diagnostics());
        String java = g.javaSource().orElseThrow();
        assertTrue(java.contains("return $subscriber -> {"), java);
        assertTrue(java.contains("$out.emit("), java);
        var map = g.sourceMap().orElseThrow();
        assertEquals(java.split("\n").length, map.generatedLineCount());
        // the line of each yield return in the generated code maps back to the line of the source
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

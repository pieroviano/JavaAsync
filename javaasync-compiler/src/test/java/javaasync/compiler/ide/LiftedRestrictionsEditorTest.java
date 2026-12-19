package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The editor features where the lifted restrictions JA9004 to JA9007 matter: async methods of anonymous and local
 * classes inside async bodies, local classes in a block with {@code await}, and values of types that cannot be written.
 */
class LiftedRestrictionsEditorTest {

    private static final String URI = "file:///proj/src/demo/Lifted.jasync";

    private final Workspace workspace = new Workspace();

    @AfterEach
    void close() {
        workspace.close();
    }

    private static String source(String body) {
        return """
                package demo;

                import java.util.concurrent.CompletableFuture;
                import java.util.function.Function;

                public class Lifted {
                    CompletableFuture<String> load(String s) {
                        return CompletableFuture.completedFuture(s);
                    }

                %s
                }
                """.formatted(body);
    }

    private Marked open(String body) {
        String text = source(body);
        int offset = text.indexOf('|');
        Marked m = new Marked(offset < 0 ? text : text.substring(0, offset) + text.substring(offset + 1), offset);
        workspace.setDocument(URI, m.text());
        return m;
    }

    private record Marked(String text, int offset) {
    }

    @Test
    void anAsyncMethodOfAnAnonymousClassInAnAsyncMethodHasNoProblems() {
        Marked m = open("""
                    public async CompletableFuture<String> run() {
                        String prefix = await load("p");
                        Function<String, CompletableFuture<String>> f = new Function<>() {
                            @Override
                            public async CompletableFuture<String> apply(String s) {
                                return aw|ait load(prefix + s);
                            }
                        };
                        return await f.apply("x");
                    }
                """);
        Analysis a = workspace.analyze(URI);
        assertEquals(List.of(), a.problems());
        AwaitInfo info = a.awaitAt(m.offset()).orElseThrow();
        assertEquals("java.lang.String", info.resultType());
        List<String> keywords = a.semanticTokens().stream().filter(t -> t.type().equals("keyword"))
                .map(t -> m.text().substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.stream().filter("async"::equals).count() >= 2, keywords.toString());
    }

    @Test
    void errorsInANestedAsyncMethodAreReportedAtTheirPosition() {
        open("""
                    public async CompletableFuture<String> run() {
                        Function<String, CompletableFuture<String>> f = new Function<>() {
                            @Override
                            public async CompletableFuture<String> apply(String s) {
                                int n = "no";
                                return await load(s);
                            }
                        };
                        return await f.apply("x");
                    }
                """);
        Analysis a = workspace.analyze(URI);
        assertEquals(1, a.problems().size(), a.problems().toString());
        assertTrue(a.problems().get(0).diagnostic().message().contains("incompatible types"),
                a.problems().get(0).diagnostic().message());
    }

    @Test
    void generateWritesLocalClassesAndNestedMethodsWithoutRestrictions() {
        open("""
                    record Pair(String a, int b) { }

                    public async CompletableFuture<String> run() {
                        class Service {
                            async CompletableFuture<String> go(String x) {
                                return await load(x) + "!";
                            }
                        }
                        var anonymous = new Object() {
                            @Override
                            public String toString() {
                                return "anon";
                            }
                        };
                        Object o = new Pair("a", 1);
                        if (o instanceof Pair(String a, int b)) {
                            await load(a);
                            return a + b + await new Service().go("a") + anonymous;
                        }
                        return "none";
                    }
                """);
        assertEquals(List.of(), workspace.analyze(URI).problems());
        Generated g = workspace.generate(URI);
        assertEquals(List.of(), g.diagnostics());
        String java = g.javaSource().orElseThrow();
        assertTrue(java.indexOf("class Service") < java.indexOf("final class $Frame"), java);
        assertTrue(java.contains("state machine for async method 'go'"), java);
        assertEquals(java.split("\n").length, g.sourceMap().orElseThrow().generatedLineCount());
    }

    @Test
    void aLocalClassThatUsesAFrameVariableIsReportedWhenGenerating() {
        open("""
                    public async CompletableFuture<String> run() {
                        String s = await load("x");
                        class Local extends Object {
                            String g() {
                                return s;
                            }
                        }
                        return new Local().g();
                    }
                """);
        assertEquals(List.of(), workspace.analyze(URI).problems(), "known only after generating");
        Generated g = workspace.generate(URI);
        assertTrue(g.hasErrors(), g.toString());
        assertEquals(javaasync.compiler.DiagnosticCode.LOCAL_TYPE_IN_ASYNC, g.diagnostics().get(0).code());
    }

    @Test
    void anAsyncMethodOfAnAnonymousClassInAnOrdinaryMethodIsAnalyzedAndGenerated() {
        Marked m = open("""
                    Function<String, CompletableFuture<String>> make(String prefix) {
                        return new Function<>() {
                            @Override
                            public async CompletableFuture<String> apply(String s) {
                                String r = aw|ait load(prefix + s);
                                return r + this.getClass().getSimpleName();
                            }
                        };
                    }
                """);
        Analysis a = workspace.analyze(URI);
        assertEquals(List.of(), a.problems());
        assertEquals("java.lang.String", a.awaitAt(m.offset()).orElseThrow().resultType());
        List<String> keywords = a.semanticTokens().stream().filter(t -> t.type().equals("keyword"))
                .map(t -> m.text().substring(t.range().start(), t.range().end())).toList();
        assertTrue(keywords.contains("async") && keywords.contains("await"), keywords.toString());
        Generated g = workspace.generate(URI);
        assertEquals(List.of(), g.diagnostics());
        String java = g.javaSource().orElseThrow();
        assertTrue(java.contains("state machine for async method 'apply'"), java);
        assertEquals(java.split("\n").length, g.sourceMap().orElseThrow().generatedLineCount());
    }

    @Test
    void anErrorInAnAsyncMethodOfALocalClassInAnOrdinaryMethodIsReported() {
        open("""
                    void run() {
                        class Local {
                            async CompletableFuture<String> go() {
                                int n = "no";
                                return await load("x");
                            }
                        }
                    }
                """);
        Analysis a = workspace.analyze(URI);
        assertEquals(1, a.problems().size(), a.problems().toString());
        assertTrue(a.problems().get(0).diagnostic().message().contains("incompatible types"),
                a.problems().get(0).diagnostic().message());
    }
}

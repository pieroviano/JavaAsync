package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The source map of generated code. Golden files live next to the generated code in
 * {@code src/test/resources/golden}; run with {@code -DupdateGolden=true} to rewrite them, then review the diff.
 */
class SourceMapTest {

    private static final Path EXAMPLES = Paths.get("..", "examples");
    private static final Path GOLDEN = Paths.get("src", "test", "resources", "golden");
    private static final boolean UPDATE = Boolean.getBoolean("updateGolden");

    /** Compiles the sources together, as the CLI does; results by source name. */
    private static Map<String, CompilationResult> compileAll(Map<String, String> sources) {
        List<SourceFile> files = new ArrayList<>();
        sources.forEach((name, text) -> files.add(new SourceFile(name, text)));
        Map<String, CompilationResult> results = new java.util.LinkedHashMap<>();
        for (CompilationResult r : new JavaAsyncCompiler().compile(files, CompilerOptions.defaults())) {
            assertEquals(List.of(), r.diagnostics());
            results.put(r.source().name(), r);
        }
        return results;
    }

    private static CompilationResult compile(String name, String text) {
        CompilationResult r = new JavaAsyncCompiler().compile(new SourceFile(name, text));
        assertEquals(List.of(), r.diagnostics());
        return r;
    }

    private static List<String> lines(String text) {
        List<String> lines = new ArrayList<>(List.of(text.split("\r?\n", -1)));
        if (lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    /** The generated line that has exactly this text (ignoring indentation), which must be unique. */
    private static int generatedLine(CompilationResult r, String trimmed) {
        List<String> generated = lines(r.javaSource().orElseThrow());
        List<Integer> found = new ArrayList<>();
        for (int i = 0; i < generated.size(); i++) {
            if (generated.get(i).strip().equals(trimmed)) {
                found.add(i + 1);
            }
        }
        assertEquals(1, found.size(), "lines equal to '" + trimmed + "': " + found);
        return found.get(0);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Properties

    /** Checks what must hold for every map: all lines are mapped, to lines of the source. */
    private static void assertWellFormed(CompilationResult r) {
        SourceMap map = r.sourceMap().orElseThrow();
        List<String> generated = lines(r.javaSource().orElseThrow());
        int sourceLines = lines(r.source().text()).size();
        assertEquals(generated.size(), map.generatedLineCount());
        for (int g = 1; g <= generated.size(); g++) {
            int s = map.sourceLine(g);
            assertTrue(s >= 1 && s <= sourceLines, "generated line " + g + " maps to " + s);
        }
    }

    /**
     * A line of generated code that is a line of the source, and appears once in the source, maps to that line:
     * copied statements, and the code around the methods, keep their lines.
     */
    private static void assertUniqueLinesKeepTheirSource(CompilationResult r) {
        SourceMap map = r.sourceMap().orElseThrow();
        List<String> source = lines(r.source().text());
        Map<String, List<Integer>> bySource = new HashMap<>();
        for (int i = 0; i < source.size(); i++) {
            bySource.computeIfAbsent(source.get(i).strip(), k -> new ArrayList<>()).add(i + 1);
        }
        List<String> generated = lines(r.javaSource().orElseThrow());
        int checked = 0;
        for (int g = 1; g <= generated.size(); g++) {
            String text = generated.get(g - 1).strip();
            List<Integer> origin = bySource.get(text);
            if (origin != null && origin.size() == 1 && text.length() > 12 && !text.startsWith("//")) {
                assertEquals(origin.get(0), map.sourceLine(g), "generated line " + g + ": " + text);
                checked++;
            }
        }
        assertTrue(checked > 0);
    }

    @Test
    void awaitOnExecutorIsMappedToItsLine() {
        CompilationResult r = compile("T.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Executor;

                class T {
                    async CompletableFuture<String> m(CompletableFuture<String> f, Executor ex) {
                        String a = "x";
                        String b = await f
                                on ex;
                        return a + b;
                    }
                }
                """);

        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(7, map.sourceLine(generatedLine(r, "$executor.execute($frame.$step);")));
    }

    @Test
    void forAwaitHeaderAndBodyAreMappedToTheirLines() {
        CompilationResult r = compile("T.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Flow;

                class T {
                    int sink;
                    async CompletableFuture<Integer> m(Flow.Publisher<Integer> p) {
                        int total = 0;
                        for (await Integer i : p) {
                            total += i;
                            sink = total;
                        }
                        return total;
                    }
                }
                """);

        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(8, map.sourceLine(generatedLine(r, "if ($frame.$s0.request()) {")));
        assertEquals(8, map.sourceLine(generatedLine(r, "if ($frame.$s0.subscribe($pub)) {")));
        assertEquals(8, map.sourceLine(generatedLine(r, "$frame.$s0.close();")));
        assertEquals(9, map.sourceLine(generatedLine(r, "$frame.total += $frame.i;")));
        assertEquals(10, map.sourceLine(generatedLine(r, "sink = $frame.total;")));
        assertEquals(12, map.sourceLine(generatedLine(r, "$result.complete($frame.total);")));
    }

    @Test
    void streamMethodsMapTheirYieldReturnsAndTheirWrapperToTheirLines() {
        CompilationResult r = compile("S.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Flow;

                class S {
                    int sink;
                    CompletableFuture<Integer> f() { return CompletableFuture.completedFuture(1); }
                    async Flow.Publisher<Integer> m(int n) {
                        for (int i = 0; i < n; i++) {
                            sink = i;
                            yield return await f() + i;
                        }
                        yield return -1;
                    }
                }
                """);

        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(7, map.sourceLine(generatedLine(r, "return $subscriber -> {")));
        assertEquals(9, map.sourceLine(generatedLine(r, "sink = $frame.i;")));
        assertEquals(10, map.sourceLine(generatedLine(r, "$frame.$item = $frame.$await0 + $frame.i;")));
        assertEquals(12, map.sourceLine(generatedLine(r, "$frame.$item = -1;")));
        assertEquals(7, map.sourceLine(generatedLine(r, "$out.open($frame.$step);")));
    }


    @Test
    void streamLambdaBodiesMapTheirYieldReturnsAndTheirWrapperToTheirLines() {
        CompilationResult r = compile("S.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Flow;
                import java.util.function.Function;

                class S {
                    int sink;
                    CompletableFuture<Integer> f() { return CompletableFuture.completedFuture(1); }
                    Function<Integer, Flow.Publisher<Integer>> m() {
                        return async n -> {
                            for (int i = 0; i < n; i++) {
                                sink = i;
                                yield return await f() + i;
                            }
                            yield return -1;
                        };
                    }
                }
                """);

        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(9, map.sourceLine(generatedLine(r, "return $subscriber -> {")));
        assertEquals(11, map.sourceLine(generatedLine(r, "sink = $frame.i;")));
        assertEquals(12, map.sourceLine(generatedLine(r, "$frame.$item = $frame.$await0 + $frame.i;")));
        assertEquals(14, map.sourceLine(generatedLine(r, "$frame.$item = -1;")));
        assertEquals(9, map.sourceLine(generatedLine(r, "$out.open($frame.$step);")));
    }
    @Test
    void cancellableLambdaChecksMapToTheirAwaitLines() {
        CompilationResult r = compile("Example.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Supplier;
                class Example {
                    CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                    Supplier<CompletableFuture<String>> top() {
                        return async(cancellable) () -> {
                            String a = await f();
                            return a;
                        };
                    }
                    async CompletableFuture<String> m() {
                        Supplier<CompletableFuture<String>> inner = async(cancellable) () -> {
                            String c = await f();
                            return c + "?";
                        };
                        return await inner.get();
                    }
                }
                """);

        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(7, map.sourceLine(generatedLine(r, "if ($result.isCancelled()) {")));
        assertEquals(13, map.sourceLine(generatedLine(r, "if ($result$1.isCancelled()) {")));
        assertEquals(14, map.sourceLine(generatedLine(r, "$result$1.complete($frame$1.c + \"?\");")));
    }

    @Test
    void asyncLambdaBodiesMapToTheirLines() {
        CompilationResult r = compile("Example.jasync", """
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Supplier;
                class Example {
                    CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                    Supplier<CompletableFuture<String>> top() {
                        return async () -> {
                            String a = await f();
                            String b = await f();
                            return a + b + "!";
                        };
                    }
                    async CompletableFuture<String> m() {
                        Supplier<CompletableFuture<String>> inner = async () -> {
                            String c = await f();
                            return c + "?";
                        };
                        return await inner.get();
                    }
                }
                """);

        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(8, map.sourceLine(generatedLine(r, "$frame.b = $frame.$await1;")));
        assertEquals(9, map.sourceLine(generatedLine(r, "$result.complete($frame.a + $frame.b + \"!\");")));
        assertEquals(14, map.sourceLine(generatedLine(r, "$frame$1.c = $frame$1.$await0$1;")));
        assertEquals(15, map.sourceLine(generatedLine(r, "$result$1.complete($frame$1.c + \"?\");")));
        assertEquals(17, map.sourceLine(generatedLine(r, "$frame.$state = 1; // await, line 17")));
        assertEquals(17, map.sourceLine(generatedLine(r, "$result.complete($frame.$await0);")));
    }

    private static final String LOCAL_CLASS_SOURCE = """
            package t;
            import java.util.concurrent.CompletableFuture;

            public class Case {
                static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                public async CompletableFuture<String> m() {
                    class S {
                        int n;
                        %s
                    }
                    S s = new S();
                    String r = await f();
                    return r + s.n;
                }
            }
            """;

    @Test
    void aMovedLocalClassKeepsItsLines() {
        CompilationResult r = compile("Case.jasync", LOCAL_CLASS_SOURCE.formatted("int twice() { return n * 2; }"));
        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(7, map.sourceLine(generatedLine(r, "class S {")));
        assertEquals(8, map.sourceLine(generatedLine(r, "int n;")));
        assertEquals(9, map.sourceLine(generatedLine(r, "int twice() { return n * 2; }")));
        List<String> generated = lines(r.javaSource().orElseThrow());
        int frame = generated.indexOf(generated.stream().filter(l -> l.strip().equals("final class $Frame {"))
                .findFirst().orElseThrow());
        assertEquals("}", generated.get(frame - 1).strip());
        assertEquals(10, map.sourceLine(frame));
    }

    @Test
    void aMovedLocalClassWithAnAsyncMethodKeepsItsLines() {
        CompilationResult r = compile("Case.jasync", LOCAL_CLASS_SOURCE.formatted(
                "async CompletableFuture<String> go() { return await f(); }"));
        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        List<String> generated = lines(r.javaSource().orElseThrow());
        int last = -1;
        for (int i = 0; i < generated.size(); i++) {
            if (generated.get(i).strip().equals("final class $Frame {")) {
                last = i + 1; // the frame of m comes after the class, and the frame of go inside it
            }
        }
        assertEquals("}", generated.get(last - 2).strip());
        assertEquals(10, map.sourceLine(last - 1), "the brace that closes the class is at line 10");
        assertEquals(7, map.sourceLine(generatedLine(r, "class S {")));
        assertEquals(8, map.sourceLine(generatedLine(r, "int n;")));
        for (int g = generatedLine(r, "class S {"); g < last; g++) {
            int s = map.sourceLine(g);
            assertTrue(s >= 7 && s <= 10, "generated line " + g + " maps to " + s + ": " + generated.get(g - 1));
        }
    }

    @Test
    void anAsyncMethodOfAnAnonymousClassKeepsItsLines() {
        CompilationResult r = compile("Case.jasync", """
                package t;
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Supplier;

                public class Case {
                    static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                    public async CompletableFuture<String> m() {
                        Supplier<CompletableFuture<String>> s = new Supplier<>() {
                            @Override
                            public async CompletableFuture<String> get() {
                                String a = await f();
                                return a + "!";
                            }
                        };
                        String after = "done";
                        return await s.get() + after;
                    }
                }
                """);
        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(11, map.sourceLine(generatedLine(r, "$frame$1.a = $frame$1.$await0$1;")));
        assertEquals(12, map.sourceLine(generatedLine(r, "$result$1.complete($frame$1.a + \"!\");")));
        assertEquals(15, map.sourceLine(generatedLine(r, "$frame.after = \"done\";")));
    }

    @Test
    void equivalenceScenariosAreFullyMappedAndKeepTheirLines() {
        CompilationResult r = compile("Case.jasync", EquivalenceTest.sourceText());
        assertWellFormed(r);
        assertUniqueLinesKeepTheirSource(r);
    }

    @Test
    void switchExpressionArmsAndYieldsMapToTheirLines() {
        String source = """
                import java.util.concurrent.CompletableFuture;
                class Example {
                    CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                    async CompletableFuture<String> m(int k) {
                        String s = switch (k) {
                            case 1 -> await f();
                            default -> {
                                String t = await f();
                                yield t + "!";
                            }
                        };
                        assert await f() != null : "never";
                        return s;
                    }
                }
                """;
        CompilationResult r = compile("Example.jasync", source);
        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(8, map.sourceLine(generatedLine(r, "$frame.t = $frame.$await1;")));
        assertEquals(9, map.sourceLine(generatedLine(r, "$frame.$t0 = $frame.t + \"!\";")));
        assertEquals(12, map.sourceLine(generatedLine(r, "throw new java.lang.AssertionError(\"never\");")));
    }

    @Test
    void examplesAreFullyMappedAndKeepTheirLines() throws IOException {
        for (CompilationResult r : compileAll(examples()).values()) {
            assertWellFormed(r);
            assertUniqueLinesKeepTheirSource(r);
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Specific behavior

    private static final String TWO_METHODS = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class Two {
                int before = 1;

                public async CompletableFuture<String> first() {
                    String a = await load("a");
                    String b = await load(
                            "b");
                    return a + b;
                }

                int between = 2;

                public async
                        CompletableFuture<Void> second() {
                    int x = 5;
                    await CompletableFuture.completedFuture(x);
                }

                int after = 3;

                private CompletableFuture<String> load(String s) {
                    return CompletableFuture.completedFuture(s);
                }
            }
            """;

    @Test
    void synthesizedStatementsMapToTheirSourceStatement() {
        CompilationResult r = compile("Two.jasync", TWO_METHODS);
        SourceMap map = r.sourceMap().orElseThrow();
        assertWellFormed(r);
        // 'a' is hoisted into the frame: its declaration, and the assignment after the await, map to line 9.
        assertEquals(9, map.sourceLine(generatedLine(r, "String a;")));
        assertEquals(9, map.sourceLine(generatedLine(r, "$frame.a = $frame.$await0;")));
        assertEquals(12, map.sourceLine(generatedLine(r, "$result.complete($frame.a + $frame.b);")));
        // Statements of the second method; the removed line break after 'async' must not shift what follows.
        assertEquals(19, map.sourceLine(generatedLine(r, "$frame.x = 5;")));
        assertEquals(25, map.sourceLine(generatedLine(r, "private CompletableFuture<String> load(String s) {")));
    }

    @Test
    void codeOutsideAsyncMethodsKeepsItsLine() {
        CompilationResult r = compile("Two.jasync", TWO_METHODS);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(6, map.sourceLine(generatedLine(r, "int before = 1;")));
        assertEquals(15, map.sourceLine(generatedLine(r, "int between = 2;")));
        assertEquals(23, map.sourceLine(generatedLine(r, "int after = 3;")));
        assertEquals(1, map.sourceLine(1));
        assertEquals(1, map.sourceLine(2));
    }

    @Test
    void methodFramingBelongsToTheDeclaration() {
        CompilationResult r = compile("Two.jasync", TWO_METHODS);
        SourceMap map = r.sourceMap().orElseThrow();
        List<String> generated = lines(r.javaSource().orElseThrow());
        List<Integer> frames = new ArrayList<>();
        for (int g = 1; g <= generated.size(); g++) {
            if (generated.get(g - 1).strip().equals("final class $Frame {")) {
                frames.add(map.sourceLine(g));
            }
        }
        assertEquals(List.of(8, 18), frames);
        List<Integer> runs = new ArrayList<>();
        for (int g = 1; g <= generated.size(); g++) {
            if (generated.get(g - 1).equals("        $frame.$step.run();")) {
                runs.add(map.sourceLine(g));
            }
        }
        assertEquals(List.of(8, 18), runs);
    }

    @Test
    void crLfSourcesAreMapped() {
        CompilationResult r = compile("Two.jasync", TWO_METHODS.replace("\n", "\r\n"));
        SourceMap map = r.sourceMap().orElseThrow();
        assertWellFormed(r);
        assertEquals(9, map.sourceLine(generatedLine(r, "String a;")));
        assertEquals(23, map.sourceLine(generatedLine(r, "int after = 3;")));
    }

    @Test
    void fileWithoutAsyncMethodsIsMappedLineForLine() {
        String text = "package p;\n\nclass A {\n    int x;\n}\n";
        CompilationResult r = compile("A.jasync", text);
        assertEquals(text, r.javaSource().orElseThrow());
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(5, map.generatedLineCount());
        for (int i = 1; i <= 5; i++) {
            assertEquals(i, map.sourceLine(i));
        }
    }

    @Test
    void sourceContainingTheMarkerCharacterIsUnaffected() {
        String text = TWO_METHODS.replace("int before = 1;", "String before = \"﷐B0;\";");
        CompilationResult r = compile("Two.jasync", text);
        assertTrue(r.javaSource().orElseThrow().contains("\"﷐B0;\""));
        assertWellFormed(r);
        assertEquals(23, r.sourceMap().orElseThrow().sourceLine(generatedLine(r, "int after = 3;")));
    }

    @Test
    void mapIsAbsentWhenThereAreErrors() {
        CompilationResult r = new JavaAsyncCompiler().compile(new SourceFile("Bad.jasync", "class { "));
        assertTrue(r.hasErrors());
        assertTrue(r.sourceMap().isEmpty());
    }

    @Test
    void reverseLookupFindsAllGeneratedLines() {
        CompilationResult r = compile("Two.jasync", TWO_METHODS);
        SourceMap map = r.sourceMap().orElseThrow();
        int line = generatedLine(r, "String a;");
        assertTrue(map.generatedLines(9).contains(line));
        assertTrue(map.generatedLines(9).size() > 1);
        assertEquals(List.of(), map.generatedLines(1000));
    }

    // ---------------------------------------------------------------------------------------------------------
    // Formats

    @Test
    void jsonSidecarFormat() {
        SourceMap map = SourceMap.of("A\"b.jasync", "A.java", new int[] {1, 1, 2, 3});
        assertEquals("{\"version\":1,\"source\":\"A\\\"b.jasync\",\"generated\":\"A.java\",\"lines\":[1,1,2,3]}\n",
                map.toJson());
    }

    @Test
    void smapFormat() {
        SourceMap map = SourceMap.of("Hello.jasync", "Hello.java", new int[] {1, 1, 2, 3, 3, 7, 8});
        assertEquals("""
                SMAP
                Hello.java
                JavaAsync
                *S JavaAsync
                *F
                + 1 Hello.jasync
                src/main/jasync/demo/Hello.jasync
                *L
                1#1:1
                1#1,3:2
                3#1:5
                7#1,2:6
                *E
                """, map.toSmap("src\\main\\jasync\\demo\\Hello.jasync"));
    }

    // ---------------------------------------------------------------------------------------------------------
    // Golden files

    private static Map<String, String> examples() throws IOException {
        Map<String, String> sources = new java.util.TreeMap<>();
        try (Stream<Path> s = Files.walk(EXAMPLES)) {
            for (Path file : s.filter(p -> p.toString().endsWith(".jasync")).sorted().toList()) {
                sources.put(file.toString(), Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        return sources;
    }

    private static void assertGolden(Path golden, String actual) throws IOException {
        if (UPDATE) {
            Files.createDirectories(golden.getParent());
            Files.writeString(golden, actual, StandardCharsets.UTF_8);
        }
        assertTrue(Files.exists(golden), "Missing golden file " + golden);
        assertEquals(Files.readString(golden, StandardCharsets.UTF_8).replace("\r\n", "\n"), actual,
                "Source map differs from " + golden);
    }

    @Test
    void examplesMatchGoldenMaps() throws IOException {
        for (CompilationResult r : compileAll(examples()).values()) {
            Path golden = GOLDEN.resolve(r.outputPath());
            // The SMAP file path is relative to the examples root here, as it would be to a project root.
            String sourcePath = Paths.get("..").relativize(Paths.get(r.source().name())).toString();
            assertGolden(golden.resolveSibling(golden.getFileName() + ".jasyncmap"), r.sourceMap().orElseThrow().toJson());
            assertGolden(golden.resolveSibling(golden.getFileName() + ".smap"),
                    r.sourceMap().orElseThrow().toSmap(sourcePath));
        }
    }

    @Test
    void equivalenceScenariosMatchGoldenMap() throws IOException {
        CompilationResult r = compile("Case.jasync", EquivalenceTest.sourceText());
        assertFalse(r.sourceMap().isEmpty());
        assertGolden(GOLDEN.resolve("sourcemap").resolve("EquivalenceCase.java.jasyncmap"),
                r.sourceMap().orElseThrow().toJson());
    }

    @Test
    void anAsyncMethodOfAnAnonymousClassInAnOrdinaryMethodKeepsItsLines() {
        CompilationResult r = compile("Case.jasync", """
                package t;
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Supplier;

                public class Case {
                    static CompletableFuture<String> f() { return CompletableFuture.completedFuture("x"); }
                    public Supplier<CompletableFuture<String>> m() {
                        String tag = "t";
                        return new Supplier<>() {
                            @Override
                            public async CompletableFuture<String> get() {
                                String a = await f();
                                return a + tag;
                            }
                        };
                    }
                }
                """);
        assertWellFormed(r);
        SourceMap map = r.sourceMap().orElseThrow();
        assertEquals(12, map.sourceLine(generatedLine(r, "$frame.a = $frame.$await0;")));
        assertEquals(13, map.sourceLine(generatedLine(r, "$result.complete($frame.a + tag);")));
    }
}

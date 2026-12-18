package javaasync.lsp;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Measures the latency of the requests on a 500-line file against a class path of about 30 jars (the dependencies
 * of the server), after the edit that precedes each request. It prints a table; the bounds it asserts are
 * regression guards well above the budget of the plan (completion 150 ms, diagnostics 500 ms at the 95th
 * percentile), because shared build machines are slower than a developer machine.
 */
class LatencyTest {

    @TempDir
    Path dir;

    ServerHarness h;
    String uri;
    String text;

    @BeforeEach
    void start() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        h = new ServerHarness(dir, 400);
        h.initialize();
        List<String> classPath = Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                .filter(p -> p.endsWith(".jar")).toList();
        h.remote.configure(new Protocol.ConfigureParams(List.of(new ProjectConfig(dir.toUri().toString(), classPath,
                null, null, null, null))));
        StringBuilder sb = new StringBuilder("""
                package demo;

                import java.util.ArrayList;
                import java.util.List;
                import java.util.Map;
                import java.util.HashMap;
                import java.util.concurrent.CompletableFuture;
                import org.eclipse.lsp4j.Position;

                public class Big {
                    private final Map<String, List<String>> cache = new HashMap<>();
                    private int counter;

                    CompletableFuture<String> load(String key) {
                        return CompletableFuture.completedFuture(key);
                    }

                """);
        for (int i = 0; i < 38; i++) {
            sb.append("""
                        /** Method %1$d. */
                        public async CompletableFuture<String> m%1$d(String name, int times) {
                            String value = await load(name + %1$d);
                            List<String> list = cache.computeIfAbsent(value, k -> new ArrayList<>());
                            for (int i = 0; i < times; i++) {
                                list.add(value.toUpperCase() + i);
                            }
                            Position p = new Position(%1$d, times);
                            counter += list.size() + p.getLine();
                            String other = await load(value.trim());
                            return other + counter;
                        }

                    """.formatted(i));
        }
        sb.append("}\n");
        text = sb.toString();
        uri = h.write("src/main/jasync/demo/Big.jasync", text);
        h.open(uri, text);
        h.await("diagnostics", () -> h.client.latest.containsKey(uri));
        assertTrue(text.lines().count() > 500, "lines: " + text.lines().count());
    }

    @AfterEach
    void stop() throws Exception {
        h.close();
    }

    private Position positionOf(String marker, int delta) {
        int offset = text.indexOf(marker) + delta;
        return new LineIndex(text).position(offset);
    }

    private long time(Runnable r) {
        long t0 = System.nanoTime();
        r.run();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    }

    private void edit(int i) {
        // A change that moves nothing: the analysis cannot be reused.
        h.change(uri, text.replace("private int counter;", "private int counter; // " + i));
    }

    private double[] measure(String name, int rounds, Supplier<java.util.concurrent.CompletableFuture<?>> request)
            throws Exception {
        return measure(name, rounds, false, request);
    }

    /**
     * @param afterDiagnostics wait until the diagnostics of the edit are published before the request, as when the user
     *                         pauses typing (the analysis is then reused); otherwise the request follows the edit
     */
    private double[] measure(String name, int rounds, boolean afterDiagnostics,
                             Supplier<java.util.concurrent.CompletableFuture<?>> request) throws Exception {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < rounds + 3; i++) {
            long published = h.client.count(uri);
            edit(i);
            if (afterDiagnostics) {
                h.await("diagnostics", () -> h.client.count(uri) > published);
            }
            long t = time(() -> {
                try {
                    request.get().get(60, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (i >= 3) { // the first rounds warm up the JIT and the caches
                times.add(t);
            }
            if (!afterDiagnostics) { // let the debounced diagnostics of the edit run before the next one
                h.await("diagnostics", () -> h.client.count(uri) > published);
            }
        }
        times.sort(Long::compare);
        double p50 = times.get(times.size() / 2);
        double p95 = times.get((int) Math.ceil(times.size() * 0.95) - 1);
        System.out.printf("LATENCY %-22s n=%d p50=%4.0f ms  p95=%4.0f ms  max=%4d ms%n", name, times.size(), p50, p95,
                times.get(times.size() - 1));
        return new double[] {p50, p95};
    }

    @Test
    void latencyOfTheRequests() throws Exception {
        var service = h.remote.getTextDocumentService();
        var id = new TextDocumentIdentifier(uri);
        // After "value." of the first method, with the code of the method otherwise complete.
        String completionText = text;
        String statement = "list.add(value.toUpperCase() + i);";
        double[] completionMember = measureWith("completion after dot", 25, statement, "\n        value.",
                service::completion);
        double[] completionScope = measureWith("completion of a name", 25, statement, "\n        co",
                service::completion);
        double[] hoverCold = measure("hover right after edit", 25, () ->
                service.hover(new HoverParams(id, positionOf("value.toUpperCase", 3))));
        double[] hover = measure("hover after diagnostics", 25, true, () -> service.hover(new HoverParams(id, positionOf("value.toUpperCase", 3))));
        double[] signature = measure("signature help", 25,
                () -> service.signatureHelp(new SignatureHelpParams(id, positionOf("new Position(0", 13))));
        double[] definition = measure("definition", 25, true,
                () -> service.definition(new DefinitionParams(id, positionOf("counter += list", 3))));
        double[] tokens = measure("semantic tokens", 15, true, () -> service.semanticTokensFull(new SemanticTokensParams(id)));
        long diagnostics = diagnosticsLatency();
        System.out.println("LATENCY diagnostics: " + diagnostics + " ms from the edit, of which 400 ms debounce (median of 15)");
        assertTrue(completionMember[1] < 1000, "completion after dot p95 " + completionMember[1]);
        assertTrue(completionScope[1] < 1000, "completion of a name p95 " + completionScope[1]);
        assertTrue(hoverCold[1] < 1500 && hover[1] < 1500 && signature[1] < 1500 && definition[1] < 1500 && tokens[1] < 1500);
        assertTrue(diagnostics < 400 + 1500, "diagnostics " + diagnostics);
        assertTrue(completionText.length() > 0);
    }

    /** Like {@link #measure} with {@code insert} typed after the first {@code statement}, the cursor at its end. */
    private double[] measureWith(String name, int rounds, String statement, String insert,
                                 java.util.function.Function<CompletionParams, java.util.concurrent.CompletableFuture<?>> request)
            throws Exception {
        String saved = text;
        int at = text.indexOf(statement) + statement.length();
        text = text.substring(0, at) + insert + text.substring(at);
        try {
            int offset = at + insert.length();
            return measure(name, rounds, () -> request.apply(new CompletionParams(new TextDocumentIdentifier(uri),
                    new LineIndex(text).position(offset))));
        } finally {
            text = saved;
        }
    }

    private long diagnosticsLatency() throws Exception {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            long before = h.client.count(uri);
            long t0 = System.nanoTime();
            edit(100 + i);
            h.await("diagnostics", () -> h.client.count(uri) > before);
            if (i >= 3) {
                times.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
            }
        }
        times.sort(Long::compare);
        return times.get(times.size() / 2);
    }
}

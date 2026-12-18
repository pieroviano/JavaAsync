package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import javaasync.compiler.ide.Analysis;
import javaasync.compiler.ide.Generated;
import javaasync.compiler.ide.Problem;
import javaasync.compiler.ide.Workspace;
import javaasync.compiler.parse.ParsedUnit;
import org.antlr.v4.runtime.Token;
import org.junit.jupiter.api.Test;

/**
 * Incomplete and wrong code is what an editor sees most of the time. Deleting, duplicating and cutting off tokens
 * of valid inputs must never make the analysis throw, and must not make javac or JavaAsync fail internally.
 */
class FuzzTest {

    private static final String URI = "file:///fuzz/Case.jasync";
    private static final Path EXAMPLES = Paths.get("..", "examples");

    private static Map<String, String> inputs() throws IOException {
        Map<String, String> inputs = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(EXAMPLES)) {
            for (Path file : s.filter(p -> p.toString().endsWith(".jasync")).sorted().toList()) {
                inputs.put(file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        inputs.put("Scenarios", EquivalenceTest.sourceText());
        inputs.put("Small", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Small {
                    int field;

                    public async CompletableFuture<String> a(String x) {
                        String s = await b(x);
                        try {
                            for (int i = 0; i < 3; i++) {
                                s += await b("" + i);
                            }
                        } catch (RuntimeException e) {
                            return "failed " + e.getMessage();
                        } finally {
                            field++;
                        }
                        return s;
                    }

                    CompletableFuture<String> b(String s) {
                        return CompletableFuture.completedFuture(s);
                    }

                    interface I {
                        default async CompletableFuture<Void> z() {
                            await CompletableFuture.completedFuture(1);
                        }
                    }
                }
                """);
        return inputs;
    }

    /** Offsets of the tokens on the default channel, as start (inclusive) and end (exclusive). */
    private static List<int[]> tokens(String text) {
        ParsedUnit unit = ParsedUnit.parse(new SourceFile("x.jasync", text));
        List<int[]> result = new ArrayList<>();
        for (Token t : unit.tokens().getTokens()) {
            if (t.getChannel() == Token.DEFAULT_CHANNEL && t.getType() != Token.EOF) {
                result.add(new int[] {t.getStartIndex(), t.getStopIndex() + 1});
            }
        }
        return result;
    }

    private static String mutate(String text, List<int[]> tokens, Random random) {
        int[] t = tokens.get(random.nextInt(tokens.size()));
        switch (random.nextInt(5)) {
            case 0, 1:
                return text.substring(0, t[0]) + text.substring(t[1]); // delete a token
            case 2: {
                int[] u = tokens.get(random.nextInt(tokens.size()));
                int from = Math.min(t[0], u[0]);
                int to = Math.max(t[1], u[1]);
                return text.substring(0, from) + text.substring(Math.min(to, from + 200)); // delete a stretch
            }
            case 3:
                return text.substring(0, t[1]); // typing stops here
            default:
                return text.substring(0, t[1]) + text.substring(t[0], t[1]) + text.substring(t[1]); // repeated token
        }
    }

    private static void exercise(Workspace workspace, String text, Random random, String what) {
        workspace.setDocument(URI, text);
        Analysis a;
        try {
            a = workspace.analyze(URI);
        } catch (RuntimeException | StackOverflowError e) {
            throw new AssertionError("analyze threw for " + what, e);
        }
        boolean syntaxErrors = a.problems().stream().anyMatch(p -> p.diagnostic().code() == DiagnosticCode.SYNTAX);
        if (a.failure().isPresent() && !syntaxErrors) {
            // javac itself may fail on the trees of incomplete code; on valid syntax it must not.
            throw new AssertionError("analysis failed for " + what, a.failure().get());
        }
        for (Problem p : a.problems()) {
            assertTrue(p.range().end() <= text.length(), "range outside the text: " + p + " for " + what);
        }
        for (int i = 0; i < 6; i++) {
            int offset = random.nextInt(text.length() + 1);
            a.elementAt(offset);
            a.typeAt(offset);
            a.scopeAt(offset);
        }
        Generated g = workspace.generate(URI);
        assertTrue(g.diagnostics().stream().noneMatch(d -> d.code() == DiagnosticCode.INTERNAL),
                "internal error in generate for " + what + ": " + g.diagnostics());
    }

    @Test
    void mutatedInputsNeverMakeTheAnalysisFail() throws IOException {
        try (Workspace workspace = new Workspace()) {
            for (Map.Entry<String, String> input : inputs().entrySet()) {
                String text = input.getValue();
                List<int[]> tokens = tokens(text);
                Random random = new Random(input.getKey().hashCode());
                int rounds = Integer.getInteger("fuzzRounds", input.getKey().equals("Scenarios") ? 5 : 15);
                exercise(workspace, text, random, input.getKey() + " unchanged");
                for (int i = 0; i < rounds; i++) {
                    String mutated = mutate(text, tokens, random);
                    exercise(workspace, mutated, random, input.getKey() + " mutation " + i + ":\n" + mutated);
                }
            }
        }
    }
}

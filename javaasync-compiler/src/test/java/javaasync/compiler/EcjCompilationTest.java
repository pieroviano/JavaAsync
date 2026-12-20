package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The generated code must also compile with the Eclipse compiler (ECJ), the compiler behind Eclipse's JDT, with no
 * errors and no warnings. The behavior of ECJ-compiled classes is checked by running {@link ExamplesTest} and
 * {@link EquivalenceTest} with {@code -Djavaasync.test.compiler=ecj} (the {@code ecj} surefire executions).
 */
class EcjCompilationTest {

    private static final Path GOLDEN = Paths.get("src", "test", "resources", "golden");

    private static Map<String, String> goldenSources() throws IOException {
        Map<String, String> sources = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(GOLDEN)) {
            for (Path file : s.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                sources.put(GOLDEN.relativize(file).toString().replace('\\', '/'),
                        Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        assertFalse(sources.isEmpty(), "No golden files in " + GOLDEN.toAbsolutePath());
        return sources;
    }

    @ParameterizedTest
    @ValueSource(strings = {"21", "25"})
    void goldenFilesCompileWithEcj(String release) throws IOException {
        JavacHarness.compileWithEcj(goldenSources(), release, true);
    }
}

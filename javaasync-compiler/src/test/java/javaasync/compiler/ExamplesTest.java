package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javaasync.compiler.testing.JavacHarness;
import javaasync.compiler.testing.Transpile;
import org.junit.jupiter.api.Test;

/** The repository's examples must transpile, compile and run. */
class ExamplesTest {

    private static final Path EXAMPLES = Paths.get("..", "examples");
    private static final Path GOLDEN = Paths.get("src", "test", "resources", "golden");

    private static Map<String, String> examples() throws IOException {
        Map<String, String> sources = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(EXAMPLES)) {
            for (Path file : s.filter(p -> p.toString().endsWith(".jasync")).sorted().toList()) {
                sources.put(file.toString(), Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        assertFalse(sources.isEmpty(), "No examples found in " + EXAMPLES.toAbsolutePath());
        return sources;
    }

    @Test
    void milestoneOneLoadsHello() throws Exception {
        ClassLoader loader = JavacHarness.compile(Transpile.toJava(examples()));
        Object example = loader.loadClass("examples.milestone1.Example").getConstructor().newInstance();

        CompletableFuture<?> result = (CompletableFuture<?>) example.getClass().getMethod("loadAsync")
                .invoke(example);

        assertEquals("HELLO", result.get(5, TimeUnit.SECONDS));
    }

    /** Generated code is meant to be read: review changes to these files like any other code change. */
    @Test
    void generatedCodeMatchesGoldenFiles() throws IOException {
        Map<String, String> java = Transpile.toJava(examples());
        for (Map.Entry<String, String> e : java.entrySet()) {
            Path golden = GOLDEN.resolve(e.getKey());
            assertEquals(normalize(Files.readString(golden, StandardCharsets.UTF_8)), normalize(e.getValue()),
                    "Generated " + e.getKey() + " differs from " + golden);
        }
    }

    private static String normalize(String text) {
        return text.replace("\r\n", "\n");
    }
}

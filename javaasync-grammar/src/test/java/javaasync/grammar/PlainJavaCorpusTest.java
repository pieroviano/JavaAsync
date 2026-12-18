package javaasync.grammar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** The async/await delta must not break parsing of ordinary Java. */
class PlainJavaCorpusTest {

    @Test
    void parsesThisModulesJavaSources() throws IOException {
        // Hand-written sources plus the large generated parser.
        assertCorpusParses(Paths.get("src"), Paths.get("target", "generated-sources", "antlr4"));
    }

    /** Run with {@code -Djavaasync.corpus=<dir>}, e.g. an extracted JDK {@code src.zip}. */
    @Test
    @EnabledIfSystemProperty(named = "javaasync.corpus", matches = ".+")
    void parsesExternalCorpus() throws IOException {
        assertCorpusParses(Paths.get(System.getProperty("javaasync.corpus")));
    }

    private static void assertCorpusParses(Path... roots) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path root : roots) {
            try (Stream<Path> s = Files.walk(root)) {
                s.filter(f -> f.toString().endsWith(".java") && !f.endsWith("module-info.java"))
                        .sorted()
                        .forEach(files::add);
            }
        }
        assertFalse(files.isEmpty(), "No Java files found");

        List<String> failures = new ArrayList<>();
        for (Path f : files) {
            Parsing p = Parsing.parse(Files.readString(f, StandardCharsets.UTF_8));
            if (!p.errors.isEmpty()) {
                failures.add(f + ": " + p.errors.get(0));
            }
        }
        assertEquals(List.of(), failures.subList(0, Math.min(20, failures.size())),
                failures.size() + " of " + files.size() + " files failed to parse");
    }
}

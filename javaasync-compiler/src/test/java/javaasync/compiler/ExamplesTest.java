package javaasync.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The repository's examples must stay valid JavaAsync. */
class ExamplesTest {

    private static final Path EXAMPLES = Paths.get("..", "examples");

    @Test
    void examplesHaveNoErrorsOtherThanPendingTransformation() throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.walk(EXAMPLES)) {
            files = s.filter(p -> p.toString().endsWith(".jasync")).sorted().toList();
        }
        assertFalse(files.isEmpty(), "No examples found in " + EXAMPLES.toAbsolutePath());

        JavaAsyncCompiler compiler = new JavaAsyncCompiler();
        for (Path file : files) {
            CompilationResult result = compiler.compile(
                    new SourceFile(file.toString(), Files.readString(file, StandardCharsets.UTF_8)));
            // TODO(phase 3): expect no diagnostics, then compile and run the output with JavacHarness.
            List<Diagnostic> unexpected = result.diagnostics().stream()
                    .filter(d -> d.code() != DiagnosticCode.NOT_IMPLEMENTED)
                    .toList();
            assertEquals(List.of(), unexpected, file.toString());
        }
    }
}

package javaasync.compiler;

import java.util.List;
import java.util.Optional;

/**
 * The outcome of compiling one source file.
 *
 * @param source      the input
 * @param outputPath  where the generated file belongs relative to the output root, e.g. {@code com/acme/Example.java};
 *                    derived from the package declaration and the input file name
 * @param javaSource  the generated Java source; empty when there are errors
 * @param diagnostics all diagnostics, in source order
 */
public record CompilationResult(SourceFile source, String outputPath, Optional<String> javaSource,
                                List<Diagnostic> diagnostics) {

    public CompilationResult {
        diagnostics = List.copyOf(diagnostics);
    }

    public boolean hasErrors() {
        return diagnostics.stream().anyMatch(Diagnostic::isError);
    }
}

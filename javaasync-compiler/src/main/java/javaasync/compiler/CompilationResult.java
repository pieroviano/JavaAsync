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
 * @param sourceMap   which source line each line of {@code javaSource} comes from; present exactly when
 *                    {@code javaSource} is
 */
public record CompilationResult(SourceFile source, String outputPath, Optional<String> javaSource,
                                List<Diagnostic> diagnostics, Optional<SourceMap> sourceMap) {

    public CompilationResult {
        diagnostics = List.copyOf(diagnostics);
    }

    public CompilationResult(SourceFile source, String outputPath, Optional<String> javaSource,
                             List<Diagnostic> diagnostics) {
        this(source, outputPath, javaSource, diagnostics, Optional.empty());
    }

    public boolean hasErrors() {
        return diagnostics.stream().anyMatch(Diagnostic::isError);
    }
}

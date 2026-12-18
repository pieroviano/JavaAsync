package javaasync.compiler.ide;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.SourceMap;

/**
 * The generated Java for one document.
 *
 * @param uri         the document
 * @param outputPath  where the file belongs relative to the output root, e.g. {@code com/acme/Example.java}
 * @param javaSource  the Java text; empty if the document, or a file it depends on, has errors
 * @param sourceMap   the map from the lines of {@code javaSource} to the lines of the document; present with it
 * @param diagnostics all diagnostics of the document, including the restrictions of the transformation, which
 *                    {@link Workspace#analyze} does not report
 */
public record Generated(String uri, String outputPath, Optional<String> javaSource, Optional<SourceMap> sourceMap,
                        List<Diagnostic> diagnostics) {

    public Generated {
        Objects.requireNonNull(uri);
        Objects.requireNonNull(outputPath);
        Objects.requireNonNull(javaSource);
        Objects.requireNonNull(sourceMap);
        diagnostics = List.copyOf(diagnostics);
    }

    public boolean hasErrors() {
        return diagnostics.stream().anyMatch(Diagnostic::isError);
    }
}

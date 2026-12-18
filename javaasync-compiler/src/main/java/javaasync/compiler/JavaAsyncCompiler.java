package javaasync.compiler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.TokenStreamRewriter;

/** Compiles one JavaAsync source file to standard Java source. Stateless and thread-safe. */
public final class JavaAsyncCompiler {

    private static final Comparator<Diagnostic> SOURCE_ORDER =
            Comparator.comparingInt(Diagnostic::line).thenComparingInt(Diagnostic::column);

    public CompilationResult compile(SourceFile source) {
        ParsedUnit unit = ParsedUnit.parse(source);
        String outputPath = outputPath(unit);
        if (!unit.syntaxErrors().isEmpty()) {
            return new CompilationResult(source, outputPath, Optional.empty(), unit.syntaxErrors());
        }

        AsyncValidator.Result validation = AsyncValidator.validate(unit);
        List<Diagnostic> diagnostics = new ArrayList<>(validation.diagnostics());
        if (diagnostics.isEmpty()) {
            // The async transformation is the next implementation phase; never emit untransformed async code.
            for (AsyncMethod m : validation.methods()) {
                diagnostics.add(Diagnostic.error(DiagnosticCode.NOT_IMPLEMENTED, source.name(), m.name().getLine(),
                        m.name().getCharPositionInLine() + 1,
                        "transformation of async method '" + m.name().getText() + "' is not implemented yet"));
            }
        }
        diagnostics.sort(SOURCE_ORDER);
        if (diagnostics.stream().anyMatch(Diagnostic::isError)) {
            return new CompilationResult(source, outputPath, Optional.empty(), diagnostics);
        }

        // Source-preserving rewriter: transformations will edit token ranges, keeping comments and layout.
        TokenStreamRewriter rewriter = new TokenStreamRewriter(unit.tokens());
        return new CompilationResult(source, outputPath, Optional.of(rewriter.getText()), diagnostics);
    }

    /** {@code <package path>/<input base name>.java}, e.g. {@code com/acme/Example.java}. */
    private static String outputPath(ParsedUnit unit) {
        String fileName = unit.source().baseName() + ".java";
        JavaAsyncParser.PackageDeclarationContext pkg = unit.tree().packageDeclaration();
        if (pkg == null || pkg.qualifiedName() == null) {
            return fileName;
        }
        return pkg.qualifiedName().getText().replace('.', '/') + "/" + fileName;
    }
}

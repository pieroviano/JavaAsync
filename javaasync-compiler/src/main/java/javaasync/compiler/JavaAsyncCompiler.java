package javaasync.compiler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.analysis.AwaitPlacement;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.compiler.semantic.JavacAttribution;
import javaasync.compiler.semantic.SemanticModel;
import javaasync.compiler.transform.AsyncMethodTransformer;
import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.TokenStreamRewriter;

/**
 * Compiles JavaAsync source files to standard Java source. Stateless and thread-safe.
 *
 * <p>Files are compiled together, so that they can refer to each other. Pipeline: parse, validate, check await
 * placement, attribute types with javac, transform async methods. If any file has errors, no file gets output.
 */
public final class JavaAsyncCompiler {

    private static final Comparator<Diagnostic> SOURCE_ORDER =
            Comparator.comparingInt(Diagnostic::line).thenComparingInt(Diagnostic::column);

    /** Compiles a single file with default options. */
    public CompilationResult compile(SourceFile source) {
        return compile(List.of(source), CompilerOptions.defaults()).get(0);
    }

    /** Compiles the files together; returns one result per file, in input order. */
    public List<CompilationResult> compile(List<SourceFile> sources, CompilerOptions options) {
        List<FileState> files = new ArrayList<>();
        for (SourceFile source : sources) {
            files.add(new FileState(ParsedUnit.parse(source)));
        }

        for (FileState f : files) {
            f.diagnostics.addAll(f.unit.syntaxErrors());
            if (!f.diagnostics.isEmpty()) {
                continue;
            }
            AsyncValidator.Result validation = AsyncValidator.validate(f.unit);
            f.diagnostics.addAll(validation.diagnostics());
            f.methods = validation.methods();
            if (f.diagnostics.isEmpty()) {
                for (AsyncMethod m : f.methods) {
                    f.diagnostics.addAll(AwaitPlacement.check(f.unit.source(), m));
                    if (isNestedInAnotherAsyncMethod(m, f.methods)) {
                        f.diagnostics.add(Diagnostic.error(DiagnosticCode.LOCAL_TYPE_IN_ASYNC, f.unit.source().name(),
                                m.name().getLine(), m.name().getCharPositionInLine() + 1,
                                "async methods inside the body of another async method are not supported yet"));
                    }
                }
            }
        }
        if (anyErrors(files) || files.stream().allMatch(f -> f.methods.isEmpty())) {
            return results(files, f -> f.unit.source().text());
        }

        List<JavacAttribution.Unit> units = files.stream()
                .map(f -> new JavacAttribution.Unit(f.unit, f.outputPath(), f.methods))
                .toList();
        JavacAttribution.Result attribution = JavacAttribution.attribute(units, options.classPath());
        for (Diagnostic d : attribution.errors()) {
            files.stream().filter(f -> f.unit.source().name().equals(d.source())).findFirst()
                    .orElse(files.get(0)).diagnostics.add(d);
        }
        if (anyErrors(files)) {
            return results(files, null);
        }

        for (int i = 0; i < files.size(); i++) {
            FileState f = files.get(i);
            SemanticModel model = attribution.models().get(i);
            for (AsyncMethod m : f.methods) {
                f.diagnostics.addAll(AsyncMethodTransformer.transform(f.unit, m, model, f.rewriter));
            }
        }
        return results(files, f -> f.rewriter.getText());
    }

    private static boolean isNestedInAnotherAsyncMethod(AsyncMethod m, List<AsyncMethod> all) {
        int start = m.declaration().getStart().getStartIndex();
        return all.stream().anyMatch(other -> other != m
                && other.body().getStart().getStartIndex() < start
                && start < other.body().getStop().getStopIndex());
    }

    private static boolean anyErrors(List<FileState> files) {
        return files.stream().anyMatch(f -> f.diagnostics.stream().anyMatch(Diagnostic::isError));
    }

    private static List<CompilationResult> results(List<FileState> files,
                                                   java.util.function.Function<FileState, String> output) {
        boolean errors = anyErrors(files);
        return files.stream().map(f -> {
            f.diagnostics.sort(SOURCE_ORDER);
            Optional<String> text = errors || output == null ? Optional.empty() : Optional.of(output.apply(f));
            return new CompilationResult(f.unit.source(), f.outputPath(), text, f.diagnostics);
        }).toList();
    }

    private static final class FileState {
        final ParsedUnit unit;
        final TokenStreamRewriter rewriter;
        final List<Diagnostic> diagnostics = new ArrayList<>();
        List<AsyncMethod> methods = List.of();

        FileState(ParsedUnit unit) {
            this.unit = unit;
            this.rewriter = new TokenStreamRewriter(unit.tokens());
        }

        /** {@code <package path>/<input base name>.java}, e.g. {@code com/acme/Example.java}. */
        String outputPath() {
            String fileName = unit.source().baseName() + ".java";
            JavaAsyncParser.PackageDeclarationContext pkg = unit.tree().packageDeclaration();
            if (pkg == null || pkg.qualifiedName() == null) {
                return fileName;
            }
            return pkg.qualifiedName().getText().replace('.', '/') + "/" + fileName;
        }
    }
}

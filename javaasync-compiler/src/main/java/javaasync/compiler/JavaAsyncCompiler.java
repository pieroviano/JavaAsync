package javaasync.compiler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.compiler.semantic.JavacAttribution;
import javaasync.compiler.semantic.SemanticModel;
import javaasync.compiler.transform.SourceMapRecorder;
import javaasync.compiler.transform.StateMachineGenerator;
import javaasync.grammar.JavaAsyncParser;
import javax.tools.StandardJavaFileManager;
import org.antlr.v4.runtime.TokenStreamRewriter;

/**
 * Compiles JavaAsync source files to standard Java source. Stateless and thread-safe.
 *
 * <p>Files are compiled together, so that they can refer to each other. Pipeline: parse, validate, attribute
 * types with javac, transform async methods into state machines. If any file has errors, no file gets output.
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
        return compile(sources, options, null);
    }

    /**
     * Like {@link #compile(List, CompilerOptions)}, with a file manager that the caller keeps between calls, to avoid
     * indexing the class path each time. Its class path must be {@code options.classPath()}, see
     * {@link javaasync.compiler.semantic.JavacAttribution#newFileManager}; {@code options.classPath()} is not read.
     * The file manager is not thread-safe, so neither is a call with it; it is not closed. Null: create one.
     */
    public List<CompilationResult> compile(List<SourceFile> sources, CompilerOptions options,
                                           StandardJavaFileManager fileManager) {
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
                f.diagnostics.addAll(AsyncValidator.nestedAsyncDiagnostics(f.unit, f.methods));
            }
        }
        if (anyErrors(files) || files.stream().allMatch(f -> f.methods.isEmpty())) {
            return results(files, JavaAsyncCompiler::unchanged);
        }

        List<JavacAttribution.Unit> units = files.stream()
                .map(f -> new JavacAttribution.Unit(f.unit, f.outputPath(), f.methods))
                .toList();
        JavacAttribution.Result attribution = fileManager == null
                ? JavacAttribution.attribute(units, options.classPath(), options.sourcePath())
                : JavacAttribution.attribute(units, fileManager);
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
                if (AsyncValidator.enclosingBody(m, f.methods) != null) {
                    continue; // an async lambda inside another body: generated with the body that contains it
                }
                f.diagnostics.addAll(StateMachineGenerator.transform(f.unit, m, model, f.rewriter, f.recorder,
                        f.methods));
            }
        }
        return results(files, f -> f.methods.isEmpty() ? unchanged(f) : generated(f));
    }

    /** The marker that tools use to recognize generated files; followed by the name of the source. */
    public static final String GENERATED_MARKER = "// @javaasync-generated source=";

    /**
     * Names the source, so that the "// line N" comments of the state machines can be followed back to it, and
     * marks the file as generated.
     */
    private static String header(FileState f) {
        String text = f.unit.source().text();
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        String fileName = fileName(f);
        return "// Generated by JavaAsync from " + fileName + "; edit that file instead."
                + " \"line N\" comments refer to it." + nl + GENERATED_MARKER + fileName + nl;
    }

    private static String fileName(FileState f) {
        String name = f.unit.source().name();
        return name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
    }

    /** The output of a file without async methods: the source, copied as it is. */
    private static Output unchanged(FileState f) {
        String text = f.unit.source().text();
        int breaks = (int) text.chars().filter(c -> c == '\n').count();
        int lines = breaks + (text.isEmpty() || text.endsWith("\n") ? 0 : 1);
        return new Output(text, SourceMap.identity(fileName(f), f.outputPath().replaceFirst("^.*/", ""), lines));
    }

    private static Output generated(FileState f) {
        SourceMapRecorder.Output out = f.recorder.finish(f.rewriter.getText(), header(f));
        String generatedName = f.outputPath().replaceFirst("^.*/", "");
        return new Output(out.text(), SourceMap.of(fileName(f), generatedName, out.sourceLines()));
    }

    private record Output(String text, SourceMap map) {
    }


    private static boolean anyErrors(List<FileState> files) {
        return files.stream().anyMatch(f -> f.diagnostics.stream().anyMatch(Diagnostic::isError));
    }

    private static List<CompilationResult> results(List<FileState> files,
                                                   java.util.function.Function<FileState, Output> output) {
        boolean errors = anyErrors(files);
        return files.stream().map(f -> {
            f.diagnostics.sort(SOURCE_ORDER);
            Output out = errors || output == null ? null : output.apply(f);
            return new CompilationResult(f.unit.source(), f.outputPath(), Optional.ofNullable(out).map(Output::text),
                    f.diagnostics, Optional.ofNullable(out).map(Output::map));
        }).toList();
    }

    private static final class FileState {
        final ParsedUnit unit;
        final TokenStreamRewriter rewriter;
        final SourceMapRecorder recorder;
        final List<Diagnostic> diagnostics = new ArrayList<>();
        List<AsyncMethod> methods = List.of();

        FileState(ParsedUnit unit) {
            this.unit = unit;
            this.rewriter = new TokenStreamRewriter(unit.tokens());
            this.recorder = new SourceMapRecorder(unit.source().text());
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

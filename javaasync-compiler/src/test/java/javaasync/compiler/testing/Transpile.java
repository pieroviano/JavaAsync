package javaasync.compiler.testing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javaasync.compiler.CompilationResult;
import javaasync.compiler.CompilerOptions;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.JavaAsyncCompiler;
import javaasync.compiler.SourceFile;

/** Test helper: JavaAsync sources to loaded classes, failing on any diagnostic. */
public final class Transpile {

    private Transpile() {
    }

    /** Transpiles the sources (file name to text) and returns the generated Java, keyed by output path. */
    public static Map<String, String> toJava(Map<String, String> sources) {
        List<SourceFile> files = new ArrayList<>();
        sources.forEach((name, text) -> files.add(new SourceFile(name, text)));
        List<CompilationResult> results = new JavaAsyncCompiler().compile(files, CompilerOptions.defaults());
        List<Diagnostic> diagnostics = results.stream().flatMap(r -> r.diagnostics().stream()).toList();
        if (!diagnostics.isEmpty()) {
            throw new AssertionError("Unexpected diagnostics: " + diagnostics);
        }
        Map<String, String> java = new LinkedHashMap<>();
        results.forEach(r -> java.put(r.outputPath(), r.javaSource().orElseThrow()));
        return java;
    }

    /** Transpiles, compiles with javac ({@code -Xlint:all -Werror}) and loads the classes. */
    public static ClassLoader load(Map<String, String> sources) {
        return JavacHarness.compile(toJava(sources));
    }

    /** Single-file shorthand: the file is named after {@code className}. */
    public static Class<?> load(String className, String source) throws ClassNotFoundException {
        String simpleName = className.substring(className.lastIndexOf('.') + 1);
        return load(Map.of(simpleName + ".jasync", source)).loadClass(className);
    }
}

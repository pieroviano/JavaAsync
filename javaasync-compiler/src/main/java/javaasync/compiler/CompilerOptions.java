package javaasync.compiler;

import java.nio.file.Path;
import java.util.List;

/**
 * Options for {@link JavaAsyncCompiler}.
 *
 * @param classPath compiled classes and jars the sources depend on, used to resolve types
 */
public record CompilerOptions(List<Path> classPath) {

    public CompilerOptions {
        classPath = List.copyOf(classPath);
    }

    public static CompilerOptions defaults() {
        return new CompilerOptions(List.of());
    }
}

package javaasync.compiler;

import java.nio.file.Path;
import java.util.List;

/**
 * Options for {@link JavaAsyncCompiler}.
 *
 * @param classPath  compiled classes and jars the sources depend on, used to resolve types
 * @param sourcePath roots of {@code .java} sources the sources depend on, for types that are not compiled yet
 *                   (javac's source path); javac parses a file there only when a type in it is used
 */
public record CompilerOptions(List<Path> classPath, List<Path> sourcePath) {

    public CompilerOptions {
        classPath = List.copyOf(classPath);
        sourcePath = List.copyOf(sourcePath);
    }

    public CompilerOptions(List<Path> classPath) {
        this(classPath, List.of());
    }

    public static CompilerOptions defaults() {
        return new CompilerOptions(List.of());
    }
}

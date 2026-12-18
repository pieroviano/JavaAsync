package javaasync.lsp;

import java.util.List;

/**
 * What the language server needs to know about one project, as the extension sends it in
 * {@code javaasync/configure}. Every field except {@code root} is optional; a missing field gets the default
 * of the Maven layout (see {@link Project}). Paths are file system paths or {@code file:} URIs.
 *
 * @param root              the project directory
 * @param classPath         the class path the sources are analyzed against (compiled classes and jars)
 * @param sourceRoots       directories with the main {@code .jasync} files
 * @param testSourceRoots   directories with the test {@code .jasync} files
 * @param generatedRoot     where the Java for the main sources is written
 * @param testGeneratedRoot where the Java for the test sources is written
 */
public record ProjectConfig(String root, List<String> classPath, List<String> sourceRoots,
                            List<String> testSourceRoots, String generatedRoot, String testGeneratedRoot) {

    public ProjectConfig(String root) {
        this(root, null, null, null, null, null);
    }
}

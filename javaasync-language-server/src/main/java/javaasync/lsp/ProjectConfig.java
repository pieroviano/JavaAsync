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
 * @param javaSourceRoots   directories with the project's {@code .java} files, where go to definition looks
 * @param outputFolders     the class output folders of the Java build (where the debugger finds the classes); the SMAP is
 *                          written into the classes there. Default: {@code target/classes} and {@code target/test-classes}
 */
public record ProjectConfig(String root, List<String> classPath, List<String> sourceRoots,
                            List<String> testSourceRoots, String generatedRoot, String testGeneratedRoot,
                            List<String> javaSourceRoots, List<String> outputFolders) {

    public ProjectConfig(String root, List<String> classPath, List<String> sourceRoots, List<String> testSourceRoots,
                         String generatedRoot, String testGeneratedRoot, List<String> javaSourceRoots) {
        this(root, classPath, sourceRoots, testSourceRoots, generatedRoot, testGeneratedRoot, javaSourceRoots, null);
    }

    public ProjectConfig(String root, List<String> classPath, List<String> sourceRoots, List<String> testSourceRoots,
                         String generatedRoot, String testGeneratedRoot) {
        this(root, classPath, sourceRoots, testSourceRoots, generatedRoot, testGeneratedRoot, null, null);
    }

    public ProjectConfig(String root) {
        this(root, null, null, null, null, null, null, null);
    }
}

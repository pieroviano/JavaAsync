package javaasync.lsp;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javaasync.compiler.ide.Analysis;
import javaasync.compiler.ide.Workspace;

/**
 * One project: the roots of its {@code .jasync} sources, where their Java goes, and the compiler workspace.
 *
 * <p>Defaults, for what {@link ProjectConfig} leaves out: with a {@code pom.xml}, {@code src/main/jasync} and
 * {@code src/test/jasync} are the source roots; without one, the project directory itself is the (main) source
 * root. Generated Java goes to {@code target/generated-sources/javaasync} and
 * {@code target/generated-test-sources/javaasync}, which is where the Maven plugin writes it too.
 */
final class Project implements AutoCloseable {

    private final Path root;
    private final Workspace workspace = new Workspace();
    private List<Path> sourceRoots = List.of();
    private List<Path> testSourceRoots = List.of();
    private Path generatedRoot;
    private Path testGeneratedRoot;
    private List<Path> javaSourceRoots = List.of();
    private List<Path> outputFolders = List.of();
    private long version;
    private final Map<String, Analysis> analyses = new HashMap<>();
    private final Map<String, Long> analysisVersions = new HashMap<>();

    Project(ProjectConfig config) {
        this.root = toPath(config.root()).toAbsolutePath().normalize();
        update(config);
    }

    /** Applies a new configuration; the workspace keeps its documents and, if the class path is unchanged, its caches. */
    synchronized void update(ProjectConfig config) {
        boolean maven = Files.isRegularFile(root.resolve("pom.xml"))
                || Files.isDirectory(root.resolve("src/main/jasync")) || Files.isDirectory(root.resolve("src/test/jasync"));
        sourceRoots = paths(config.sourceRoots(), maven ? List.of(root.resolve("src/main/jasync")) : List.of(root));
        testSourceRoots = paths(config.testSourceRoots(), maven ? List.of(root.resolve("src/test/jasync")) : List.of());
        generatedRoot = config.generatedRoot() != null ? toPath(config.generatedRoot()).toAbsolutePath().normalize()
                : root.resolve("target/generated-sources/javaasync");
        testGeneratedRoot = config.testGeneratedRoot() != null
                ? toPath(config.testGeneratedRoot()).toAbsolutePath().normalize()
                : root.resolve("target/generated-test-sources/javaasync");
        List<Path> all = new ArrayList<>(sourceRoots);
        all.addAll(testSourceRoots);
        javaSourceRoots = paths(config.javaSourceRoots(), maven
                ? List.of(root.resolve("src/main/java"), root.resolve("src/test/java")) : List.of(root));
        outputFolders = paths(config.outputFolders(), List.of(root.resolve("target/classes"), root.resolve("target/test-classes")));
        workspace.setSourcePath(all);
        workspace.setClassPath(paths(config.classPath(), List.of()));
        invalidate();
    }

    Path root() {
        return root;
    }

    /** Forget the analyses: a document, the class path or the files on disk changed. */
    synchronized void invalidate() {
        version++;
        analyses.clear();
        analysisVersions.clear();
    }

    /**
     * The analysis of a document as it is now; the last one is reused until something changes, so that requests
     * that follow the diagnostics (hover, highlight, ...) cost nothing. Call on the compiler thread.
     */
    Analysis analyze(String uri) {
        long seen;
        synchronized (this) {
            seen = version;
            Analysis cached = analyses.get(uri);
            if (cached != null && analysisVersions.get(uri) == seen) {
                return cached;
            }
        }
        Analysis fresh = workspace.analyze(uri);
        synchronized (this) {
            if (version == seen) {
                analyses.put(uri, fresh);
                analysisVersions.put(uri, seen);
            }
        }
        return fresh;
    }

    void setDocument(String uri, String text) {
        workspace.setDocument(uri, text);
        invalidate();
    }

    void closeDocument(String uri) {
        workspace.closeDocument(uri);
        invalidate();
    }

    synchronized List<Path> outputFolders() {
        return outputFolders;
    }

    synchronized List<Path> javaSourceRoots() {
        return javaSourceRoots;
    }

    Workspace workspace() {
        return workspace;
    }

    synchronized List<Path> sourceRoots() {
        List<Path> all = new ArrayList<>(sourceRoots);
        all.addAll(testSourceRoots);
        return all;
    }

    synchronized boolean isTest(Path source) {
        return testSourceRoots.stream().anyMatch(source::startsWith);
    }

    /** The folder the generated Java for this source goes to. */
    synchronized Path generatedRootFor(Path source) {
        return isTest(source) ? testGeneratedRoot : generatedRoot;
    }

    synchronized List<Path> generatedRoots() {
        return List.of(generatedRoot, testGeneratedRoot);
    }

    /** True if the file is in one of the source roots. */
    boolean hasSource(Path file) {
        return sourceRoots().stream().anyMatch(file::startsWith);
    }

    @Override
    public void close() {
        workspace.close();
    }

    static Path toPath(String pathOrUri) {
        return pathOrUri.startsWith("file:") ? Path.of(URI.create(pathOrUri)) : Path.of(pathOrUri);
    }

    private static List<Path> paths(List<String> values, List<Path> defaults) {
        if (values == null) {
            return defaults;
        }
        return values.stream().map(v -> toPath(v).toAbsolutePath().normalize()).toList();
    }
}

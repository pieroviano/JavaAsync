package javaasync.gradle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import javaasync.compiler.CompilationResult;
import javaasync.compiler.CompilerOptions;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.JavaAsyncCompiler;
import javaasync.compiler.SourceFile;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

/**
 * Translates the {@code .jasync} files of one source set to Java. Next to each {@code Name.java} it writes
 * {@code Name.java.jasyncmap} (the source map as JSON, for tools) and {@code Name.java.smap} (the JSR-45 text that is
 * written into the class files after {@code compileJava}), the same files as the Maven plugin.
 *
 * <p>Gradle decides whether the task is up to date from its inputs, so every run that is not up to date starts from an
 * empty output directory: the outputs of deleted sources go away with it.
 */
public abstract class GenerateJavaAsyncTask extends DefaultTask {

    static final String MAP_SUFFIX = ".jasyncmap";
    static final String SMAP_SUFFIX = ".smap";

    /** The {@code .jasync} files. */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceFiles();

    /** The class path that the sources are checked against. */
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    /** Folders with {@code .java} files that the sources use and that are not compiled yet. */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getJavaSourceRoots();

    /** The project directory: the SMAP names the sources relative to it. */
    @Internal
    public abstract DirectoryProperty getProjectDirectory();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @TaskAction
    public void generate() throws IOException {
        Path out = getOutputDirectory().get().getAsFile().toPath();
        deleteContents(out);
        Files.createDirectories(out);
        List<Path> sources = getSourceFiles().getFiles().stream().filter(f -> f.getName().endsWith(".jasync"))
                .map(java.io.File::toPath).sorted().toList();
        if (sources.isEmpty()) {
            return;
        }
        List<SourceFile> files = new ArrayList<>();
        for (Path s : sources) {
            files.add(new SourceFile(s.toAbsolutePath().toString(), Files.readString(s, StandardCharsets.UTF_8)));
        }
        List<Path> classPath = getClasspath().getFiles().stream().filter(java.io.File::exists).map(java.io.File::toPath)
                .toList();
        List<Path> sourcePath = getJavaSourceRoots().getFiles().stream().filter(java.io.File::isDirectory)
                .map(java.io.File::toPath).toList();
        List<CompilationResult> results = new JavaAsyncCompiler().compile(files,
                new CompilerOptions(classPath, sourcePath));

        List<Diagnostic> diagnostics = new ArrayList<>();
        results.forEach(r -> diagnostics.addAll(r.diagnostics()));
        java.util.Map<String, String> byOutput = new java.util.HashMap<>();
        for (CompilationResult r : results) {
            String previous = byOutput.putIfAbsent(r.outputPath(), r.source().name());
            if (previous != null) {
                diagnostics.add(Diagnostic.error(DiagnosticCode.JAVA, r.source().name(), 1, 1,
                        previous + " and " + r.source().name() + " both generate " + r.outputPath()));
            }
        }
        int errors = 0;
        for (Diagnostic d : diagnostics) {
            if (d.isError()) {
                errors++;
                getLogger().error(d.toString());
            } else {
                getLogger().warn(d.toString());
            }
        }
        if (errors > 0) {
            throw new GradleException("JavaAsync: " + errors + (errors == 1 ? " error" : " errors")
                    + " in the .jasync sources (see above)");
        }
        Path base = getProjectDirectory().get().getAsFile().toPath();
        for (CompilationResult r : results) {
            Path java = out.resolve(r.outputPath());
            Files.createDirectories(java.getParent());
            Files.writeString(java, r.javaSource().orElseThrow(), StandardCharsets.UTF_8);
            Files.writeString(sibling(java, MAP_SUFFIX), r.sourceMap().orElseThrow().toJson(), StandardCharsets.UTF_8);
            Files.writeString(sibling(java, SMAP_SUFFIX),
                    r.sourceMap().orElseThrow().toSmap(projectPath(base, Path.of(r.source().name()))),
                    StandardCharsets.UTF_8);
        }
        getLogger().info("JavaAsync: translated {} file(s) to {}", results.size(), out);
    }

    static Path sibling(Path java, String suffix) {
        return java.resolveSibling(java.getFileName() + suffix);
    }

    /** The source as the debugger resolves it: relative to the project, with {@code /}. */
    static String projectPath(Path baseDir, Path source) {
        Path base = baseDir.toAbsolutePath().normalize();
        Path file = source.toAbsolutePath().normalize();
        return (file.startsWith(base) ? base.relativize(file) : file).toString().replace('\\', '/');
    }

    private static void deleteContents(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                if (!p.equals(dir)) {
                    Files.delete(p);
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}

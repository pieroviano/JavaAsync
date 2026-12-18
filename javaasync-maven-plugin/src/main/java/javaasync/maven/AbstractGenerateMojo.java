package javaasync.maven;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javaasync.compiler.Diagnostic;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.sonatype.plexus.build.incremental.BuildContext;
import org.sonatype.plexus.build.incremental.DefaultBuildContext;

/** Shared by the goals that translate {@code .jasync} files to Java. */
abstract class AbstractGenerateMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    @Parameter(defaultValue = "${plugin}", readonly = true)
    PluginDescriptor plugin;

    @Component
    BuildContext buildContext;

    /** Skips the goal. */
    @Parameter(property = "javaasync.skip", defaultValue = "false")
    boolean skip;

    /** The encoding of the {@code .jasync} files and of the generated files. */
    @Parameter(property = "project.build.sourceEncoding", defaultValue = "UTF-8")
    String encoding;

    /**
     * Whether the Java sources of the project are on javac's source path, so that a {@code .jasync} file can use
     * classes of the same module that are not compiled yet. Turn it off if those sources cannot be compiled before
     * the generated ones are (for example because they need generated code of an annotation processor).
     */
    @Parameter(property = "javaasync.useSourcePath", defaultValue = "true")
    boolean useSourcePath;

    abstract File sourceDirectory();

    abstract File outputDirectory();

    abstract String stateName();

    abstract List<String> classPathElements() throws DependencyResolutionRequiredException;

    abstract List<String> sourceRoots();

    abstract String ownClassesDirectory();

    abstract void addSourceRoot(String directory);

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip) {
            getLog().info("JavaAsync: skipped");
            return;
        }
        Path output = outputDirectory().toPath().toAbsolutePath();
        Path sourceDir = sourceDirectory().toPath().toAbsolutePath();
        Charset charset = charset();
        Generator.Request request;
        try {
            List<Path> classPath = existing(classPathElements());
            List<Path> sourcePath = new ArrayList<>();
            if (useSourcePath) {
                for (Path root : existing(sourceRoots())) {
                    if (!root.toAbsolutePath().normalize().equals(output.normalize())) {
                        sourcePath.add(root);
                    }
                }
            }
            request = new Generator.Request(project.getBasedir().toPath(), sourceDir, output,
                    Path.of(project.getBuild().getDirectory()).resolve("javaasync").resolve(stateName() + ".properties"),
                    classPath, sourcePath, Path.of(ownClassesDirectory()), charset, version());
        } catch (DependencyResolutionRequiredException e) {
            throw new MojoExecutionException("The class path is not resolved: " + e.getMessage(), e);
        }

        Generator.Outcome outcome;
        try {
            outcome = new Generator().run(request);
        } catch (IOException e) {
            throw new MojoExecutionException("JavaAsync could not read or write files: " + e.getMessage(), e);
        } catch (RuntimeException | StackOverflowError e) {
            throw new MojoExecutionException("JavaAsync failed (a bug in JavaAsync; please report it): " + e, e);
        }

        for (Path source : outcome.sources()) {
            buildContext.removeMessages(source.toFile());
        }
        int errors = 0;
        for (Diagnostic d : outcome.diagnostics()) {
            File file = new File(d.source());
            int severity = d.isError() ? BuildContext.SEVERITY_ERROR : BuildContext.SEVERITY_WARNING;
            if (!(buildContext instanceof DefaultBuildContext)) {
                // The default context only prints the message, which is logged below in the usual format.
                buildContext.addMessage(file, d.line(), d.column(), d.code().id() + ": " + d.message(), severity,
                        null);
            }
            if (d.isError()) {
                errors++;
                getLog().error(d.toString());
            } else {
                getLog().warn(d.toString());
            }
        }
        if (errors > 0) {
            throw new MojoFailureException("JavaAsync: " + errors + (errors == 1 ? " error" : " errors")
                    + " in the .jasync sources");
        }

        if (!outcome.sources().isEmpty() || Files.isDirectory(output)) {
            addSourceRoot(output.toString());
        }
        if (outcome.regenerated()) {
            getLog().info("JavaAsync: translated " + outcome.sources().size() + " file(s) to " + output);
            buildContext.refresh(output.toFile());
        } else {
            getLog().info("JavaAsync: " + output + " is up to date");
        }
    }

    private Charset charset() throws MojoExecutionException {
        try {
            return encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException("Unsupported encoding " + encoding, e);
        }
    }

    private String version() {
        return plugin != null ? plugin.getVersion() : "unknown";
    }

    private static List<Path> existing(List<String> elements) {
        List<Path> result = new ArrayList<>();
        for (String element : elements) {
            Path p = Path.of(element);
            if (Files.exists(p)) {
                result.add(p);
            }
        }
        return result;
    }
}

package javaasync.maven;

import java.io.File;
import java.util.List;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * Translates the {@code .jasync} files of {@code src/main/jasync} to Java and adds the output directory to the
 * compile source roots. Runs again only when a source, the class path or the Java sources changed.
 */
@Mojo(name = "generate", defaultPhase = LifecyclePhase.GENERATE_SOURCES,
        requiresDependencyResolution = ResolutionScope.COMPILE, threadSafe = true)
public class GenerateMojo extends AbstractGenerateMojo {

    /** The directory with the {@code .jasync} files. */
    @Parameter(defaultValue = "${project.basedir}/src/main/jasync")
    File sourceDirectory;

    /** Where the Java files are written. It becomes a compile source root. */
    @Parameter(defaultValue = "${project.build.directory}/generated-sources/javaasync")
    File outputDirectory;

    @Override
    File sourceDirectory() {
        return sourceDirectory;
    }

    @Override
    File outputDirectory() {
        return outputDirectory;
    }

    @Override
    String stateName() {
        return "generate";
    }

    @Override
    List<String> classPathElements() throws DependencyResolutionRequiredException {
        return project.getCompileClasspathElements();
    }

    @Override
    List<String> sourceRoots() {
        return project.getCompileSourceRoots();
    }

    @Override
    String ownClassesDirectory() {
        return project.getBuild().getOutputDirectory();
    }

    @Override
    void addSourceRoot(String directory) {
        project.addCompileSourceRoot(directory);
    }
}

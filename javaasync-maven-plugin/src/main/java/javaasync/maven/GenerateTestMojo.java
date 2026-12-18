package javaasync.maven;

import java.io.File;
import java.util.List;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * Translates the {@code .jasync} files of {@code src/test/jasync} to Java and adds the output directory to the test
 * compile source roots.
 */
@Mojo(name = "generate-test", defaultPhase = LifecyclePhase.GENERATE_TEST_SOURCES,
        requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
public class GenerateTestMojo extends AbstractGenerateMojo {

    /** The directory with the {@code .jasync} files of the tests. */
    @Parameter(defaultValue = "${project.basedir}/src/test/jasync")
    File sourceDirectory;

    /** Where the Java files are written. It becomes a test compile source root. */
    @Parameter(defaultValue = "${project.build.directory}/generated-test-sources/javaasync")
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
        return "generate-test";
    }

    @Override
    List<String> classPathElements() throws DependencyResolutionRequiredException {
        return project.getTestClasspathElements();
    }

    @Override
    List<String> sourceRoots() {
        return project.getTestCompileSourceRoots();
    }

    @Override
    String ownClassesDirectory() {
        return project.getBuild().getTestOutputDirectory();
    }

    @Override
    void addSourceRoot(String directory) {
        project.addTestCompileSourceRoot(directory);
    }
}

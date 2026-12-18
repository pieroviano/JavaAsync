package javaasync.maven;

import java.io.File;
import java.nio.file.Path;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/** Adds the SMAP of the generated test sources to their class files. */
@Mojo(name = "inject-test-smap", defaultPhase = LifecyclePhase.PROCESS_TEST_CLASSES, threadSafe = true)
public class InjectTestSmapMojo extends AbstractInjectSmapMojo {

    /** Where {@code generate-test} wrote the Java files. */
    @Parameter(defaultValue = "${project.build.directory}/generated-test-sources/javaasync")
    File generatedDirectory;

    /** The compiled test classes. */
    @Parameter(defaultValue = "${project.build.testOutputDirectory}")
    File classesDirectory;

    @Override
    Path generatedDirectory() {
        return generatedDirectory.toPath();
    }

    @Override
    Path classesDirectory() {
        return classesDirectory.toPath();
    }
}

package javaasync.maven;

import java.io.File;
import java.nio.file.Path;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/** Adds the SMAP of the generated main sources to their class files. */
@Mojo(name = "inject-smap", defaultPhase = LifecyclePhase.PROCESS_CLASSES, threadSafe = true)
public class InjectSmapMojo extends AbstractInjectSmapMojo {

    /** Where {@code generate} wrote the Java files. */
    @Parameter(defaultValue = "${project.build.directory}/generated-sources/javaasync")
    File generatedDirectory;

    /** The compiled classes. */
    @Parameter(defaultValue = "${project.build.outputDirectory}")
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

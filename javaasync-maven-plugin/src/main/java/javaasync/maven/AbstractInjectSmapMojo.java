package javaasync.maven;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import javaasync.smap.SmapInjector;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Parameter;

/**
 * Writes the debug information of the generated files into the class files compiled from them, so that a debugger
 * shows the {@code .jasync} source (JSR-45).
 */
abstract class AbstractInjectSmapMojo extends AbstractMojo {

    /** Skips the goal. */
    @Parameter(property = "javaasync.skip", defaultValue = "false")
    boolean skip;

    abstract Path generatedDirectory();

    abstract Path classesDirectory();

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            return;
        }
        Path generated = generatedDirectory();
        Path classes = classesDirectory();
        if (!Files.isDirectory(generated) || !Files.isDirectory(classes)) {
            return;
        }
        int changed = 0;
        try (Stream<Path> walk = Files.walk(generated)) {
            List<Path> maps = walk.filter(p -> p.toString().endsWith(Generator.SMAP_SUFFIX)).sorted().toList();
            for (Path map : maps) {
                String javaName = map.getFileName().toString()
                        .substring(0, map.getFileName().toString().length() - Generator.SMAP_SUFFIX.length());
                Path packageDir = classes.resolve(generated.relativize(map.getParent()).toString());
                changed += SmapInjector.injectInto(packageDir, javaName, Files.readString(map, StandardCharsets.UTF_8))
                        .size();
            }
        } catch (IOException | UncheckedIOException e) {
            throw new MojoExecutionException("Cannot write the debug information into the class files: " + e, e);
        }
        getLog().info("JavaAsync: debug information written to " + changed + " class file(s)");
    }
}

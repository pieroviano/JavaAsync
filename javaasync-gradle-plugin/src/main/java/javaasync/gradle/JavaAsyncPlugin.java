package javaasync.gradle;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javaasync.smap.SmapInjector;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaBasePlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.plugins.ide.eclipse.model.EclipseModel;

/**
 * {@code id 'dev.javaasync'}: for every source set, translates {@code src/<set>/jasync} to Java before the Java is
 * compiled (the output folder is a Java source folder of the set), and writes the debugging line map into the class
 * files that {@code compileJava} produces.
 *
 * <p>Main sources go to {@code build/generated-sources/javaasync}, test sources to
 * {@code build/generated-test-sources/javaasync}: the folders that the VS Code extension expects.
 */
public class JavaAsyncPlugin implements Plugin<Project> {

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply(JavaBasePlugin.class);
        SourceSetContainer sourceSets = project.getExtensions().getByType(SourceSetContainer.class);
        List<TaskProvider<GenerateJavaAsyncTask>> generators = new ArrayList<>();
        sourceSets.all(sourceSet -> generators.add(configure(project, sourceSet)));

        // Buildship (the Gradle import of the Java extension of VS Code) runs these tasks when it imports the project,
        // so that the generated folder exists and is a source folder of the project.
        project.getPluginManager().apply("eclipse");
        EclipseModel eclipse = project.getExtensions().getByType(EclipseModel.class);
        eclipse.synchronizationTasks(generators.toArray());
        sourceSets.whenObjectAdded(s -> eclipse.synchronizationTasks(project.getTasks().named(taskName(s))));
    }

    static String taskName(SourceSet set) {
        return set.getName().equals("main") ? "generateJasync" : "generate" + capitalize(set.getName()) + "Jasync";
    }

    static String outputFolder(SourceSet set) {
        return switch (set.getName()) {
            case "main" -> "generated-sources/javaasync";
            case "test" -> "generated-test-sources/javaasync";
            default -> "generated-sources/javaasync-" + set.getName();
        };
    }

    private static String capitalize(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private TaskProvider<GenerateJavaAsyncTask> configure(Project project, SourceSet sourceSet) {
        File sourceDir = project.file("src/" + sourceSet.getName() + "/jasync");
        Provider<org.gradle.api.file.Directory> output = project.getLayout().getBuildDirectory().dir(outputFolder(sourceSet));
        TaskProvider<GenerateJavaAsyncTask> generate = project.getTasks().register(taskName(sourceSet),
                GenerateJavaAsyncTask.class, task -> {
                    task.setGroup("build");
                    task.setDescription("Translates the .jasync sources of the " + sourceSet.getName() + " source set to Java.");
                    task.getSourceFiles().from(project.fileTree(sourceDir, t -> t.include("**/*.jasync")));
                    task.getClasspath().from(sourceSet.getCompileClasspath());
                    // The Java folders of the set, without the generated one, which this task writes.
                    task.getJavaSourceRoots().from(project.provider(() -> sourceSet.getJava().getSrcDirs().stream()
                            .filter(d -> !d.getAbsoluteFile().equals(output.get().getAsFile().getAbsoluteFile()))
                            .toList()));
                    task.getProjectDirectory().set(project.getLayout().getProjectDirectory());
                    task.getOutputDirectory().set(output);
                });
        // A provider of the task's output directory brings the task dependency with it: compileJava runs after it.
        sourceSet.getJava().srcDir(generate.flatMap(GenerateJavaAsyncTask::getOutputDirectory));

        project.getTasks().named(sourceSet.getCompileJavaTaskName(), JavaCompile.class, compile ->
                compile.doLast("javaasyncInjectSmap", task -> injectSmap(project, generate.get(), compile)));
        return generate;
    }

    /** Writes the SMAP of each generated file into the class files compiled from it (idempotent). */
    private static void injectSmap(Project project, GenerateJavaAsyncTask generate, JavaCompile compile) {
        Path generated = generate.getOutputDirectory().get().getAsFile().toPath();
        Path classes = compile.getDestinationDirectory().get().getAsFile().toPath();
        if (!Files.isDirectory(generated) || !Files.isDirectory(classes)) {
            return;
        }
        int changed = 0;
        try (Stream<Path> walk = Files.walk(generated)) {
            for (Path map : walk.filter(p -> p.toString().endsWith(GenerateJavaAsyncTask.SMAP_SUFFIX)).sorted().toList()) {
                String name = map.getFileName().toString();
                String javaName = name.substring(0, name.length() - GenerateJavaAsyncTask.SMAP_SUFFIX.length());
                Path packageDir = classes.resolve(generated.relativize(map.getParent()).toString());
                changed += SmapInjector.injectInto(packageDir, javaName, Files.readString(map, StandardCharsets.UTF_8)).size();
            }
        } catch (IOException | UncheckedIOException e) {
            throw new org.gradle.api.GradleException("Cannot write the debug information into the class files: " + e, e);
        }
        project.getLogger().info("JavaAsync: debug information written to {} class file(s)", changed);
    }
}

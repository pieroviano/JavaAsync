package javaasync.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javaasync.smap.SmapInjector;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs real Gradle builds (TestKit) of small projects with the plugin. */
class PluginFunctionalTest {

    @TempDir
    Path project;

    @BeforeEach
    void layout() throws IOException {
        write("settings.gradle", "rootProject.name = 'sample'\n");
        write("build.gradle", """
                plugins {
                    id 'java'
                    id 'dev.javaasync'
                }
                repositories { mavenCentral() }
                java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
                tasks.withType(JavaCompile).configureEach { options.release = 17; options.compilerArgs << '-Xlint:all' << '-Werror' }
                """);
        write("src/main/jasync/demo/Greeter.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class Greeter {
                    public async CompletableFuture<String> greetAsync(String name) {
                        String prefix = await CompletableFuture.completedFuture("Hello, ");
                        return prefix + name;
                    }
                }
                """);
        write("src/main/java/demo/Main.java", """
                package demo;

                public class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println(new Greeter().greetAsync("Gradle").get());
                    }
                }
                """);
        write("src/test/jasync/demo/GreeterTestSupport.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class GreeterTestSupport {
                    public async CompletableFuture<Integer> twice(CompletableFuture<Integer> value) {
                        int v = await value;
                        return v * 2;
                    }
                }
                """);
        write("src/main/jasync/demo/UsesJava.jasync", """
                package demo;

                import java.util.concurrent.CompletableFuture;

                public class UsesJava {
                    // Helper is a plain Java class of the same project.
                    public async CompletableFuture<String> shout() {
                        String s = await CompletableFuture.completedFuture(Helper.word());
                        return s.toUpperCase();
                    }
                }
                """);
        write("src/main/java/demo/Helper.java", """
                package demo;

                final class Helper {
                    private Helper() {
                    }

                    static String word() {
                        return "hi";
                    }
                }
                """);
    }

    private void write(String name, String text) throws IOException {
        Path file = project.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private GradleRunner runner(String... args) {
        return GradleRunner.create().withProjectDir(project.toFile()).withPluginClasspath().withArguments(args)
                .forwardOutput();
    }

    @Test
    void generatesBeforeCompileAndWritesTheSmapIntoTheClasses() throws IOException {
        BuildResult result = runner("assemble", "testClasses", "--stacktrace").build();

        assertEquals(TaskOutcome.SUCCESS, result.task(":generateJasync").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, result.task(":generateTestJasync").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, result.task(":compileJava").getOutcome());

        Path generated = project.resolve("build/generated-sources/javaasync/demo/Greeter.java");
        String java = Files.readString(generated);
        assertTrue(java.contains("@javaasync-generated source=Greeter.jasync"), java);
        assertTrue(Files.isRegularFile(project.resolve("build/generated-sources/javaasync/demo/Greeter.java.jasyncmap")));
        assertTrue(Files.isRegularFile(project.resolve("build/generated-test-sources/javaasync/demo/GreeterTestSupport.java")));

        String smap = SmapInjector.read(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Greeter.class")));
        assertTrue(smap != null && smap.contains("src/main/jasync/demo/Greeter.jasync"), String.valueOf(smap));
        String testSmap = SmapInjector.read(
                Files.readAllBytes(project.resolve("build/classes/java/test/demo/GreeterTestSupport.class")));
        assertTrue(testSmap != null && testSmap.contains("src/test/jasync/demo/GreeterTestSupport.jasync"));
        // the Java class of the project that a .jasync file uses was found through the source path
        assertTrue(Files.isRegularFile(project.resolve("build/classes/java/main/demo/UsesJava.class")));
    }

    @Test
    void isUpToDateAndRegeneratesWhenASourceChanges() throws IOException {
        runner("compileJava").build();
        BuildResult second = runner("compileJava").build();
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":generateJasync").getOutcome());
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":compileJava").getOutcome());

        Path source = project.resolve("src/main/jasync/demo/Greeter.jasync");
        Files.writeString(source, Files.readString(source).replace("Hello, ", "Hi, "));
        BuildResult third = runner("compileJava").build();
        assertEquals(TaskOutcome.SUCCESS, third.task(":generateJasync").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, third.task(":compileJava").getOutcome());
        assertTrue(Files.readString(project.resolve("build/generated-sources/javaasync/demo/Greeter.java")).contains("Hi, "));
        // the recompiled classes got their SMAP again
        assertTrue(SmapInjector.read(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Greeter.class"))) != null);
    }

    @Test
    void removesTheOutputOfADeletedSource() throws IOException {
        runner("compileJava").build();
        Path generated = project.resolve("build/generated-sources/javaasync/demo/UsesJava.java");
        assertTrue(Files.isRegularFile(generated));
        Files.delete(project.resolve("src/main/jasync/demo/UsesJava.jasync"));
        runner("compileJava").build();
        assertFalse(Files.exists(generated));
        assertFalse(Files.exists(project.resolve("build/generated-sources/javaasync/demo/UsesJava.java.smap")));
    }

    @Test
    void failsWithTheFileLineAndCodeOfAnError() throws IOException {
        Path source = project.resolve("src/main/jasync/demo/Greeter.jasync");
        Files.writeString(source, Files.readString(source).replace("await CompletableFuture", "awaitt CompletableFuture"));
        BuildResult result = runner("compileJava").buildAndFail();
        assertEquals(TaskOutcome.FAILED, result.task(":generateJasync").getOutcome());
        assertTrue(result.getOutput().contains("Greeter.jasync:"), result.getOutput());
        assertTrue(result.getOutput().contains("JA"), result.getOutput());
        assertEquals(null, result.task(":compileJava"));
    }

    @Test
    void worksInAProjectWithoutJasyncSources() throws IOException {
        Files.delete(project.resolve("src/main/java/demo/Main.java"));
        for (String f : new String[] {"src/main/jasync/demo/Greeter.jasync", "src/main/jasync/demo/UsesJava.jasync",
                "src/test/jasync/demo/GreeterTestSupport.jasync"}) {
            Files.delete(project.resolve(f));
        }
        BuildResult result = runner("build").build();
        assertEquals(TaskOutcome.SUCCESS, result.task(":generateJasync").getOutcome());
    }

    @Test
    void registersTheGenerateTasksForTheEclipseImport() throws IOException {
        write("probe.gradle", """
                afterEvaluate {
                    println 'SYNC=' + eclipse.synchronizationTasks.getDependencies(null).collect { it.name }.sort()
                    println 'SRC=' + sourceSets.main.java.srcDirs.collect { it.name }.sort()
                }
                """);
        write("build.gradle", Files.readString(project.resolve("build.gradle")) + "\napply from: 'probe.gradle'\n");
        BuildResult result = runner("help").build();
        assertTrue(result.getOutput().contains("SYNC=[generateJasync, generateTestJasync]"), result.getOutput());
        assertTrue(result.getOutput().contains("javaasync"), result.getOutput());
    }
}

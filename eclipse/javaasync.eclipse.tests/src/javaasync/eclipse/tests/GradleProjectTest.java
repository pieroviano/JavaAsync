package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.document;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.JavaAsyncConsole;
import javaasync.eclipse.Notifications;
import javaasync.eclipse.Startup;
import org.eclipse.buildship.core.BuildConfiguration;
import org.eclipse.buildship.core.GradleBuild;
import org.eclipse.buildship.core.GradleCore;
import org.eclipse.buildship.core.GradleDistribution;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.ui.IEditorPart;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Phase 3 with Buildship: the sample imported with the real Buildship API. A JDT build does not run Gradle, so the files
 * that the language server writes on save are what JDT compiles.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class GradleProjectTest {

    static final NullProgressMonitor MON = new NullProgressMonitor();
    static GradleBuild build;
    static IProject project;
    static Path dir;

    /** A local Gradle installation: the property, GRADLE_HOME, or the one that "gradle" on the PATH belongs to. */
    static File gradleHome() {
        List<String> candidates = new java.util.ArrayList<>();
        candidates.add(System.getProperty("javaasync.gradle.home"));
        candidates.add(System.getenv("GRADLE_HOME"));
        for (String entry : System.getenv().getOrDefault("PATH", System.getenv().getOrDefault("Path", "")).split(File.pathSeparator)) {
            if (new File(entry, "gradle").exists() || new File(entry, "gradle.bat").exists()) {
                candidates.add(new File(entry).getParent());
            }
        }
        return candidates.stream().filter(c -> c != null && new File(c, "lib").isDirectory()).map(File::new).findFirst().orElse(null);
    }

    @BeforeClass
    public static void importProject() throws Exception {
        File gradleHome = gradleHome();
        assumeTrue("No local Gradle installation (set javaasync.gradle.home or GRADLE_HOME)", gradleHome != null);
        TestSupport.autoBuildOff();
        Notifications.setSink((severity, message) -> {
        });
        Startup.install();
        Path repo = ImportSupport.repo();
        // Buildship imports an included build into the workspace and writes .project files: use a copy.
        Path root = Files.createTempDirectory("javaasync-gradle-");
        Path plugin = root.resolve("javaasync-gradle-plugin");
        ImportSupport.copy(repo.resolve("javaasync-gradle-plugin"), plugin);
        dir = root.resolve("gradle-sample");
        ImportSupport.copy(repo.resolve("samples/vscode-sample/src"), dir.resolve("src"));
        Files.writeString(dir.resolve("settings.gradle"),
                "pluginManagement { repositories { mavenLocal(); gradlePluginPortal() }; includeBuild('"
                        + plugin.toString().replace('\\', '/') + "') }\n"
                        + "rootProject.name = 'gradle-sample'\n");
        Files.writeString(dir.resolve("build.gradle"), """
                plugins {
                    id 'java'
                    id 'dev.javaasync'
                }
                repositories { mavenCentral() }
                java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
                dependencies { testImplementation 'org.junit.jupiter:junit-jupiter:6.1.3' }
                """);
        BuildConfiguration configuration = BuildConfiguration.forRootProjectDirectory(dir.toFile())
                .gradleDistribution(GradleDistribution.forLocalInstallation(gradleHome))
                .javaHome(new File(System.getProperty("java.home")))
                .overrideWorkspaceConfiguration(true)
                .build();
        build = GradleCore.getWorkspace().createBuild(configuration);
        var result = build.synchronize(MON);
        assertTrue("synchronize: " + result.getStatus(), result.getStatus().isOK());
        ImportSupport.waitIdle(300);
        project = ResourcesPlugin.getWorkspace().getRoot().getProject("gradle-sample");
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        Notifications.setSink(null);
        if (project != null && project.exists()) {
            project.delete(false, true, null);
        }
    }

    @Test
    public void a1_buildshipMakesBothGeneratedFoldersSourceFoldersAndTheAttributeIsPutOnThem() throws Exception {
        assertTrue(ImportSupport.sourceFolders(project).toString(), TestSupport.until(() ->
                ImportSupport.generatedFolderIgnoresOptionalProblems(project, false)
                        && ImportSupport.generatedFolderIgnoresOptionalProblems(project, true), 180));
    }

    @Test
    public void a2_theAttributeSurvivesASynchronize() throws Exception {
        var result = build.synchronize(MON);
        assertTrue("synchronize: " + result.getStatus(), result.getStatus().isOK());
        ImportSupport.waitIdle(300);
        assertTrue(ImportSupport.sourceFolders(project).toString(), TestSupport.until(() ->
                ImportSupport.generatedFolderIgnoresOptionalProblems(project, false)
                        && ImportSupport.generatedFolderIgnoresOptionalProblems(project, true), 120));
    }

    @Test
    public void b1_theLayoutHasTheGradleFoldersAndTheOutputOfBuildship() throws Exception {
        IFile source = project.getFile("src/main/jasync/demo/Greeter.jasync");
        IEditorPart editor = TestSupport.open(source);
        assertNotNull(TestSupport.ask(document(editor), (w, s) -> CompletableFuture.completedFuture(s)));
        assertTrue("not sent: " + JavaAsyncConsole.text(), TestSupport.until(() -> ImportSupport.sent(project) != null
                && ImportSupport.sent(project).generatedRoot != null, 120));
        JavaAsyncApi.ProjectConfig config = ImportSupport.sent(project);
        assertTrue(config.generatedRoot, config.generatedRoot.replace('\\', '/').endsWith("build/generated-sources/javaasync"));
        assertTrue(config.testGeneratedRoot, config.testGeneratedRoot.replace('\\', '/').endsWith("build/generated-test-sources/javaasync"));
        assertTrue(config.outputFolders.toString(), config.outputFolders.stream().map(p -> p.replace('\\', '/')).anyMatch(p -> p.endsWith("bin/main")));
        assertEquals("17", config.release);
    }

    @Test
    public void b2_gradleIsNotRunByJdtSoTheGeneratedJavaComesFromTheServerOnSave() throws Exception {
        IFile source = project.getFile("src/main/jasync/demo/Greeter.jasync");
        IEditorPart editor = TestSupport.open(source);
        String text = document(editor).get();
        int last = text.lastIndexOf('}');
        TestSupport.setText(editor, text.substring(0, last)
                + "    public async java.util.concurrent.CompletableFuture<Integer> added() { return 42; }\n}\n");
        TestSupport.save(editor);
        IFile generated = project.getFile("build/generated-sources/javaasync/demo/Greeter.java");
        assertTrue("no generated Java", TestSupport.until(() -> {
            try {
                return new String(generated.getContents().readAllBytes()).contains("added()") && generated.isDerived();
            } catch (Exception e) {
                return false;
            }
        }, 120));
        TestSupport.build(project);
        assertEquals(List.of(), TestSupport.problems(project.getFile("src/main/java/demo/Main.java"), IMarker.SEVERITY_ERROR));
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_WARNING));
    }

    @Test
    public void c1_aTestInJasyncIsGeneratedIntoTheTestSourcesCompilesAndRunsWithTheJunitLauncher() throws Exception {
        IFile source = project.getFile("src/test/jasync/demo/GreeterTest.jasync");
        IFile generated = project.getFile("build/generated-test-sources/javaasync/demo/GreeterTest.java");
        IEditorPart editor = TestSupport.open(source);
        assertNotNull(TestSupport.ask(document(editor), (w, s) -> CompletableFuture.completedFuture(s)));
        String text = document(editor).get();
        TestSupport.setText(editor, text.replace("greetsTwice()", "greetsTwiceAgain()"));
        TestSupport.save(editor);
        assertTrue("no generated test", TestSupport.until(() -> {
            try {
                generated.refreshLocal(IResource.DEPTH_ZERO, null);
                return generated.exists() && generated.isDerived()
                        && new String(generated.getContents().readAllBytes()).contains("greetsTwiceAgain");
            } catch (Exception e) {
                return false;
            }
        }, 120));
        TestSupport.build(project);
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_ERROR));
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_WARNING));
        JunitSupport.Run run = JunitSupport.run(project.getName(), "demo.GreeterTest", JunitSupport.JUNIT6, 240);
        assertTrue("the session did not finish", run.finished());
        JunitSupport.Case greets = run.find("greetsTwiceAgain");
        assertNotNull("no result: " + run + "\n" + run.output(), greets);
        assertTrue("failed: " + greets.trace(), greets.passed());
    }
}

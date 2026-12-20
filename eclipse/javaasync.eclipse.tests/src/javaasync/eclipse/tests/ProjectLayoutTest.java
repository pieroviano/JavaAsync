package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javaasync.eclipse.JavaAsyncApi.ProjectConfig;
import javaasync.eclipse.ProjectLayout;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.JavaRuntime;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** What the plugin tells the server about a JDT project: the class path, the folders and the release. */
public class ProjectLayoutTest {

    static IProject library;
    static IProject app;
    static Path jar;

    @BeforeClass
    public static void createProjects() throws Exception {
        TestSupport.autoBuildOff();
        jar = Files.createTempFile("layout-lib", ".jar");
        library = TestSupport.javaProject("layout-lib", "17");
        app = TestSupport.javaProject("layout-app", "1.8");
        TestSupport.folder(app, "target/generated-sources/javaasync");
        TestSupport.folder(app, "target/generated-test-sources/javaasync");
        TestSupport.folder(library, "bin");
        IJavaProject java = JavaCore.create(app);
        java.setRawClasspath(new IClasspathEntry[] {
                JavaCore.newSourceEntry(app.getFolder("src/main/java").getFullPath()),
                JavaCore.newSourceEntry(app.getFolder("target/generated-sources/javaasync").getFullPath()),
                JavaCore.newSourceEntry(app.getFolder("target/generated-test-sources/javaasync").getFullPath()),
                JavaCore.newProjectEntry(library.getFullPath()),
                JavaCore.newLibraryEntry(new org.eclipse.core.runtime.Path(jar.toString().replace('\\', '/')), null, null),
                JavaRuntime.getDefaultJREContainerEntry() }, app.getFolder("bin").getFullPath(), null);
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        for (IProject p : new IProject[] { app, library }) {
            if (p != null && p.exists()) {
                p.delete(true, true, null);
            }
        }
        Files.deleteIfExists(jar);
    }

    private static String normalized(String path) {
        return new File(path).toPath().toAbsolutePath().normalize().toString();
    }

    @Test
    public void theReleaseIsTheCompilerComplianceOfTheProject() {
        assertEquals("17", ProjectLayout.release(JavaCore.create(library)));
        assertEquals("1.8 is Java 8", "8", ProjectLayout.release(JavaCore.create(app)));
    }

    @Test
    public void theClassPathHasTheOutputOfThisAndOfReferencedProjectsAndTheLibrariesButNotTheJre() throws Exception {
        ProjectConfig config = ProjectLayout.layout(JavaCore.create(app));
        List<String> classPath = config.classPath.stream().map(ProjectLayoutTest::normalized).toList();
        assertTrue(classPath.toString(), classPath.contains(normalized(app.getFolder("bin").getLocation().toOSString())));
        assertTrue(classPath.toString(), classPath.contains(normalized(library.getFolder("bin").getLocation().toOSString())));
        assertTrue(classPath.toString(), classPath.contains(normalized(jar.toString())));
        String jre = normalized(JavaRuntime.getVMInstall(JavaCore.create(app)).getInstallLocation().getPath());
        assertTrue(classPath.toString(), classPath.stream().noneMatch(p -> p.startsWith(jre)));
        assertEquals("the release goes along", "8", config.release);
    }

    @Test
    public void theFoldersComeFromTheSourceFoldersOfTheClassPath() throws Exception {
        ProjectConfig config = ProjectLayout.layout(JavaCore.create(app));
        assertEquals(normalized(app.getFolder("target/generated-sources/javaasync").getLocation().toOSString()),
                normalized(config.generatedRoot));
        assertEquals(normalized(app.getFolder("target/generated-test-sources/javaasync").getLocation().toOSString()),
                normalized(config.testGeneratedRoot));
        assertEquals(3, config.javaSourceRoots.size());
        assertTrue(config.javaSourceRoots.stream().map(ProjectLayoutTest::normalized)
                .anyMatch(normalized(app.getFolder("src/main/java").getLocation().toOSString())::equals));
        // Only the output of the project itself: the server writes debug information into these classes.
        assertEquals(List.of(normalized(app.getFolder("bin").getLocation().toOSString())),
                config.outputFolders.stream().map(ProjectLayoutTest::normalized).toList());
        assertTrue(config.root, config.root.startsWith("file:"));
        assertTrue(config.root, config.root.contains("layout-app"));
    }

    @Test
    public void aProjectWithoutGeneratedSourceFoldersLeavesThemToTheServer() throws Exception {
        ProjectConfig config = ProjectLayout.layout(JavaCore.create(library));
        assertNull(config.generatedRoot);
        assertNull(config.testGeneratedRoot);
        assertEquals(List.of(normalized(library.getFolder("src/main/java").getLocation().toOSString())),
                config.javaSourceRoots.stream().map(ProjectLayoutTest::normalized).toList());
    }

    @Test
    public void aGradleProjectGetsTheGradleGeneratedFoldersUntilThereAreSourceFolders() throws Exception {
        IProject gradle = TestSupport.javaProject("layout-gradle", "17");
        try {
            TestSupport.file(gradle, "build.gradle", "plugins { id 'java' }\n");
            assertTrue(ProjectLayout.isGradle(gradle));
            ProjectConfig config = ProjectLayout.layout(JavaCore.create(gradle));
            assertEquals(normalized(gradle.getLocation().append("build/generated-sources/javaasync").toOSString()),
                    normalized(config.generatedRoot));
            assertEquals(normalized(gradle.getLocation().append("build/generated-test-sources/javaasync").toOSString()),
                    normalized(config.testGeneratedRoot));
            TestSupport.file(gradle, "pom.xml", "<project/>");
            assertFalse("a Maven project is not a Gradle one", ProjectLayout.isGradle(gradle));
        } finally {
            gradle.delete(true, true, null);
        }
    }

    @Test
    public void onlyProjectsWithJasyncFilesAreSent() throws Exception {
        assertFalse(ProjectLayout.hasJasync(library));
        TestSupport.file(library, "src/main/jasync/a/A.jasync", "package a;\nclass A {}\n");
        assertTrue(ProjectLayout.hasJasync(library));
        assertNotNull(ResourcesPlugin.getWorkspace().getRoot().getProject("layout-lib"));
        assertTrue(ProjectLayout.jasyncProjects().stream().anyMatch(p -> p.getElementName().equals("layout-lib")));
        assertFalse(ProjectLayout.jasyncProjects().stream().anyMatch(p -> p.getElementName().equals("layout-app")));
    }
}

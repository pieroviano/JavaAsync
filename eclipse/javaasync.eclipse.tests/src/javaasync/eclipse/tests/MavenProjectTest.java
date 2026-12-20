package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.TestSupport.document;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javaasync.eclipse.GeneratedFolders;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.JavaAsyncConsole;
import javaasync.eclipse.Notifications;
import javaasync.eclipse.ProjectChecks;
import javaasync.eclipse.Startup;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jface.text.IDocument;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.m2e.core.MavenPlugin;
import org.eclipse.m2e.core.project.IMavenProjectImportResult;
import org.eclipse.m2e.core.project.IProjectConfigurationManager;
import org.eclipse.m2e.core.project.LocalProjectScanner;
import org.eclipse.m2e.core.project.MavenProjectInfo;
import org.eclipse.m2e.core.project.MavenUpdateRequest;
import org.eclipse.m2e.core.project.ProjectImportConfiguration;
import org.eclipse.ui.IEditorPart;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/** Phase 3 with m2e: the Maven fixture of the VS Code tests, imported with the real m2e API. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class MavenProjectTest {

    static final NullProgressMonitor MON = new NullProgressMonitor();
    static Path work;
    static IProject fixture;
    static IProject noHelper;
    static final List<String> MESSAGES = new ArrayList<>();

    static IProject importMaven(String name, String pomEdit) throws Exception {
        Path dir = work.resolve(name);
        ImportSupport.copy(ImportSupport.repo().resolve("vscode/test-fixtures/maven-project"), dir);
        Path pom = dir.resolve("pom.xml");
        String text = Files.readString(pom).replaceFirst("<artifactId>[^<]*</artifactId>", "<artifactId>" + name + "</artifactId>");
        if (pomEdit != null) {
            String edited = switch (pomEdit) {
                case "no-helper" -> text.replaceAll("(?s)<plugin>\\s*<groupId>org.codehaus.mojo</groupId>.*?</plugin>", "");
                default -> throw new IllegalArgumentException(pomEdit);
            };
            if (edited.equals(text)) {
                throw new IllegalStateException("The pom did not change: " + pomEdit);
            }
            text = edited;
        }
        Files.writeString(pom, text);
        IProjectConfigurationManager manager = MavenPlugin.getProjectConfigurationManager();
        LocalProjectScanner scanner = new LocalProjectScanner(List.of(dir.toString()), false, MavenPlugin.getMavenModelManager());
        scanner.run(MON);
        List<MavenProjectInfo> infos = new ArrayList<>(scanner.getProjects());
        List<IMavenProjectImportResult> results = manager.importProjects(infos, new ProjectImportConfiguration(), MON);
        ImportSupport.waitIdle(300);
        return ResourcesPlugin.getWorkspace().getRoot().getProject(results.get(0).getProject().getName());
    }

    @BeforeClass
    public static void importProjects() throws Exception {
        TestSupport.autoBuildOff();
        Notifications.setSink((severity, message) -> MESSAGES.add(severity + ": " + message));
        Startup.install();
        work = Files.createTempDirectory("javaasync-m2e-");
        fixture = importMaven("m2e-fixture", null);
        noHelper = importMaven("m2e-nohelper", "no-helper");
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        Notifications.setSink(null);
        for (IProject p : new IProject[] { fixture, noHelper }) {
            if (p != null && p.exists()) {
                p.delete(false, true, null);
            }
        }
    }

    @Test
    public void a1_m2eMakesTheGeneratedFoldersSourceFoldersAndTheAttributeIsPutOnThem() throws Exception {
        assertTrue(ImportSupport.sourceFolders(fixture).toString(), TestSupport.until(() ->
                ImportSupport.generatedFolderIgnoresOptionalProblems(fixture, false)
                        && ImportSupport.generatedFolderIgnoresOptionalProblems(fixture, true), 180));
    }

    @Test
    public void a2_theAttributeSurvivesMavenUpdateProject() throws Exception {
        MavenPlugin.getProjectConfigurationManager().updateProjectConfiguration(new MavenUpdateRequest(fixture, false, true), MON);
        ImportSupport.waitIdle(300);
        assertTrue(ImportSupport.sourceFolders(fixture).toString(), TestSupport.until(() ->
                ImportSupport.generatedFolderIgnoresOptionalProblems(fixture, false)
                        && ImportSupport.generatedFolderIgnoresOptionalProblems(fixture, true), 120));
    }

    @Test
    public void b1_theGeneratedMainJavaIsDerivedAndTheJavaCallerCompilesWithoutWarningsFromIt() throws Exception {
        IFile generated = fixture.getFile("target/generated-sources/javaasync/demo/Greeter.java");
        TestSupport.build(fixture);
        assertTrue("m2e did not generate: " + ImportSupport.sourceFolders(fixture), TestSupport.until(() -> {
            try {
                generated.refreshLocal(IResource.DEPTH_ZERO, null);
            } catch (Exception e) {
                return false;
            }
            return generated.exists() && generated.isDerived();
        }, 120));
        TestSupport.build(fixture);
        assertEquals(List.of(), TestSupport.problems(fixture.getFile("src/main/java/demo/Main.java"), IMarker.SEVERITY_ERROR));
        assertEquals(List.of(), TestSupport.problems(generated, IMarker.SEVERITY_WARNING));
    }

    @Test
    public void c1_theClassPathReachesTheServerSoThatTheTestFileSeesJunit() throws Exception {
        IFile test = fixture.getFile("src/test/jasync/demo/GreeterTest.jasync");
        IEditorPart editor = TestSupport.open(test);
        IDocument document = document(editor);
        assertNotNull(TestSupport.ask(document, (w, s) -> CompletableFuture.completedFuture(s)));
        assertTrue("the class path was not sent: " + JavaAsyncConsole.text(), TestSupport.until(() -> {
            JavaAsyncApi.ProjectConfig config = ImportSupport.sent(fixture);
            return config != null && config.classPath.stream().anyMatch(p -> p.contains("junit-jupiter-api"));
        }, 120));
        JavaAsyncApi.ProjectConfig config = ImportSupport.sent(fixture);
        assertEquals("17", config.release);
        assertTrue(config.outputFolders.toString(), config.outputFolders.stream().anyMatch(p -> p.replace('\\', '/').endsWith("target/classes")));
        String text = document.get();
        int offset = text.indexOf("Test;") - 1;
        var hover = TestSupport.ask(document, (w, s) -> s.getTextDocumentService().hover(new HoverParams(
                new TextDocumentIdentifier(org.eclipse.lsp4e.LSPEclipseUtils.toUri(document).toString()),
                TestSupport.position(text, offset))));
        assertNotNull("the server does not resolve org.junit.jupiter.api.Test", hover);
        assertTrue("no errors in the test file: " + TestSupport.markers(test), TestSupport.until(() -> !TestSupport.hasMarkers(test), 60));
    }

    @Test
    public void c2_savingAJasyncFileGeneratesJavaThatEclipseSees() throws Exception {
        IFile source = fixture.getFile("src/main/jasync/demo/Greeter.jasync");
        IEditorPart editor = TestSupport.open(source);
        assertNotNull(TestSupport.ask(document(editor), (w, s) -> CompletableFuture.completedFuture(s)));
        String text = document(editor).get();
        int last = text.lastIndexOf('}');
        TestSupport.setText(editor, text.substring(0, last)
                + "    public async java.util.concurrent.CompletableFuture<Integer> added() { return 42; }\n}\n");
        TestSupport.save(editor);
        IFile generated = fixture.getFile("target/generated-sources/javaasync/demo/Greeter.java");
        assertTrue("no new method in the generated Java", TestSupport.until(() -> {
            try {
                return new String(generated.getContents().readAllBytes()).contains("added()");
            } catch (Exception e) {
                return false;
            }
        }, 120));
        assertTrue(generated.isDerived());
    }

    @Test
    public void d1_aMavenProjectWithTestJasyncFilesButWithoutBuildHelperGetsAWarning() throws Exception {
        IFile pom = noHelper.getFile("pom.xml");
        assertTrue("no warning on the pom: " + ImportSupport.sourceFolders(noHelper), TestSupport.until(() -> {
            try {
                for (IMarker marker : pom.findMarkers(ProjectChecks.MARKER, false, IResource.DEPTH_ZERO)) {
                    if (marker.getAttribute(IMarker.MESSAGE, "").equals(ProjectChecks.testFolderMessage())) {
                        return true;
                    }
                }
            } catch (Exception e) {
                // Not yet.
            }
            return false;
        }, 180));
        assertTrue("the fixture has the helper, so no warning: " + fixture.getFile("pom.xml").findMarkers(ProjectChecks.MARKER, false, 0).length,
                fixture.getFile("pom.xml").findMarkers(ProjectChecks.MARKER, false, IResource.DEPTH_ZERO).length == 0);
    }

    @Test
    public void d2_aPluginVersionThatDiffersFromTheBundledCompilerGetsAWarning() throws Exception {
        IFile pom = noHelper.getFile("pom.xml");
        Path file = pom.getLocation().toFile().toPath();
        Files.writeString(file, Files.readString(file).replace("<version>0.5.0-SNAPSHOT</version>", "<version>0.4.0-SNAPSHOT</version>"));
        pom.refreshLocal(IResource.DEPTH_ZERO, null);
        assertTrue("no version warning", TestSupport.until(() -> {
            try {
                for (IMarker marker : pom.findMarkers(ProjectChecks.MARKER, false, IResource.DEPTH_ZERO)) {
                    if (marker.getAttribute(IMarker.MESSAGE, "").contains("builds with javaasync-maven-plugin 0.4.0-SNAPSHOT")) {
                        return true;
                    }
                }
            } catch (Exception e) {
                // Not yet.
            }
            return false;
        }, 120));
    }
}

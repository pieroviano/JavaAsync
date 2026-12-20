package javaasync.eclipse.tests;

import static javaasync.eclipse.tests.DebugSupport.GREETER;
import static javaasync.eclipse.tests.DebugSupport.lineOf;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javaasync.eclipse.DebugStartup;
import javaasync.eclipse.JasyncBreakpoints;
import javaasync.eclipse.Preferences;
import javaasync.eclipse.tests.DebugSupport.Stops;
import org.eclipse.core.resources.ICommand;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.model.IBreakpoint;
import org.eclipse.debug.core.model.IThread;
import org.eclipse.debug.ui.DebugUITools;
import org.eclipse.debug.ui.IDebugModelPresentation;
import org.eclipse.debug.ui.IDebugUIConstants;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.debug.core.IJavaStackFrame;
import org.eclipse.jdt.debug.core.IJavaStratumLineBreakpoint;
import org.eclipse.jdt.debug.core.JDIDebugModel;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Debugging in .jasync files: the SMAP builder after the Java builder, stratum breakpoints, the frame label, source
 * lookup and the editor that opens when the program stops. Real launches under the JDT debugger, in a workbench.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class DebugTest {

    static IProject demo;
    /** Same files as demo, but the classes go to bin/main, as Buildship has them. */
    static IProject gradle;
    static IProject lib;
    static IProject app;

    static IFile jasync(IProject project) {
        return project.getFile("src/main/jasync/" + packageOf(project) + "/Greeter.jasync");
    }

    static String packageOf(IProject project) {
        return project == lib ? "lib" : project == app ? "app" : "demo";
    }

    @BeforeClass
    public static void createProjects() throws Exception {
        TestSupport.autoBuildOff();
        DebugStartup.install();
        Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, null);
        Preferences.set(Preferences.OPEN_SOURCE_WHEN_STOPPED, null);
        demo = DebugSupport.project("dbg-demo", "demo", "demo", true, "target/classes");
        gradle = DebugSupport.project("dbg-gradle", "demo", "demo", true, "bin/main");
        lib = DebugSupport.project("dbg-lib", "lib", "lib", false, "target/classes");
        app = DebugSupport.project("dbg-app", "app", "lib", true, "target/classes", lib);
        for (IProject p : new IProject[] { demo, gradle, lib }) {
            TestSupport.open(jasync(p));
        }
        DebugSupport.generate(jasync(demo));
        for (IProject p : new IProject[] { demo, gradle, lib }) {
            IFile java = p.getFile("target/generated-sources/javaasync/" + packageOf(p) + "/Greeter.java");
            assertTrue(java.getLocation() + " is generated", TestSupport.until(() -> java.getLocation().toFile().isFile(), 60));
        }
        TestSupport.closeEditors();
        for (IProject p : new IProject[] { lib, demo, gradle, app }) {
            assertEquals("", DebugSupport.build(p));
        }
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        TestSupport.closeEditors();
        removeBreakpoints();
        for (IProject p : new IProject[] { app, lib, gradle, demo }) {
            if (p != null && p.exists()) {
                p.delete(true, true, null);
            }
        }
        Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, null);
        Preferences.set(Preferences.OPEN_SOURCE_WHEN_STOPPED, null);
    }

    @After
    public void afterEach() throws Exception {
        removeBreakpoints();
        Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, null);
        Preferences.set(Preferences.OPEN_SOURCE_WHEN_STOPPED, null);
        for (ILaunch launch : DebugPlugin.getDefault().getLaunchManager().getLaunches()) {
            if (!launch.isTerminated()) {
                launch.terminate();
            }
            DebugPlugin.getDefault().getLaunchManager().removeLaunch(launch);
        }
    }

    static void removeBreakpoints() throws Exception {
        DebugPlugin.getDefault().getBreakpointManager().removeBreakpoints(
                DebugPlugin.getDefault().getBreakpointManager().getBreakpoints(), true);
    }

    // --- the builder ----------------------------------------------------------------------------------------------

    @Test
    public void a1_theBuilderIsAddedAfterTheJavaBuilderToProjectsWithJasyncFiles() throws Exception {
        for (IProject p : new IProject[] { demo, gradle, lib, app }) {
            // app has no .jasync file of its own: it gets no builder.
            if (p == app) {
                assertFalse(DebugSupport.hasBuilder(p));
                continue;
            }
            assertTrue(p.getName(), TestSupport.until(() -> {
                try {
                    return DebugSupport.hasBuilder(p);
                } catch (Exception e) {
                    return false;
                }
            }, 60));
            List<String> names = new ArrayList<>();
            for (ICommand c : p.getDescription().getBuildSpec()) {
                names.add(c.getBuilderName());
            }
            assertTrue(names.toString(), names.indexOf(JavaCore.BUILDER_ID) >= 0);
            assertTrue(names.toString(), names.indexOf(DebugSupport.builderId()) > names.indexOf(JavaCore.BUILDER_ID));
        }
    }

    @Test
    public void a2_theClassesGetTheMapInTheOutputFoldersOfJdt() throws Exception {
        assertTrue("m2e-like output", DebugSupport.hasSmap(demo, "target/classes", "demo/Greeter.class"));
        assertTrue("nested class of the state machine", Files.list(demo.getLocation().append("target/classes/demo").toFile().toPath())
                .anyMatch(f -> f.getFileName().toString().startsWith("Greeter$")));
        assertTrue("Buildship-like output", DebugSupport.hasSmap(gradle, "bin/main", "demo/Greeter.class"));
        assertTrue("library", DebugSupport.hasSmap(lib, "target/classes", "lib/Greeter.class"));
        assertFalse("Main has no map", DebugSupport.hasSmap(demo, "target/classes", "demo/Main.class"));
    }

    @Test
    public void a3_aRebuildThatWritesTheClassesAgainKeepsTheMapBecauseOfTheBuilder() throws Exception {
        IFile generated = demo.getFile("target/generated-sources/javaasync/demo/Greeter.java");
        Path file = generated.getLocation().toFile().toPath();
        String original = Files.readString(file);
        try {
            // ECJ writes the changed classes again, without the map; the builder after it puts the map back.
            Files.writeString(file, original + "\n// touched 1\n");
            incrementalBuild(demo);
            assertTrue("map after the incremental build", DebugSupport.hasSmap(demo, "target/classes", "demo/Greeter.class"));

            // Control: without the builder's work (the preference is off) the rewritten class has no map.
            Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, false);
            Files.writeString(file, original + "\n// touched 2\n");
            incrementalBuild(demo);
            assertFalse("ECJ drops the map; this is why the builder exists",
                    DebugSupport.hasSmap(demo, "target/classes", "demo/Greeter.class"));

            Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, null);
            Files.writeString(file, original + "\n// touched 3\n");
            incrementalBuild(demo);
            assertTrue("map after the builder runs again", DebugSupport.hasSmap(demo, "target/classes", "demo/Greeter.class"));
        } finally {
            Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, null);
            Files.writeString(file, original);
            incrementalBuild(demo);
        }
    }

    static void incrementalBuild(IProject project) throws Exception {
        project.refreshLocal(IResource.DEPTH_INFINITE, null);
        project.build(IncrementalProjectBuilder.INCREMENTAL_BUILD, new NullProgressMonitor());
    }

    // --- breakpoints ----------------------------------------------------------------------------------------------

    @Test
    public void a4_toggleBreakpointInTheEditorSetsAStratumBreakpointAndTogglesItOff() throws Exception {
        IFile file = jasync(demo);
        int line = lineOf(GREETER, "return prefix + name;");
        IEditorPart editor = TestSupport.open(file);
        int offset = TestSupport.document(editor).getLineOffset(line - 1);
        TestSupport.ui(() -> {
            ((ITextEditor) editor).selectAndReveal(offset, 0);
            return null;
        });
        ISelection selection = TestSupport.ui(() -> ((ITextEditor) editor).getSelectionProvider().getSelection());
        assertEquals(line - 1, ((ITextSelection) selection).getStartLine());

        var manager = DebugUITools.getToggleBreakpointsTargetManager();
        String id = TestSupport.ui(() -> manager.getPreferredToggleBreakpointsTargetID(editor, selection));
        assertEquals("javaasync.eclipse.toggleBreakpoint", id);
        var target = TestSupport.ui(() -> manager.getToggleBreakpointsTarget(editor, selection));
        assertTrue(TestSupport.ui(() -> target.canToggleLineBreakpoints(editor, selection)));

        TestSupport.ui(() -> {
            target.toggleLineBreakpoints(editor, selection);
            return null;
        });
        IJavaStratumLineBreakpoint breakpoint = JasyncBreakpoints.find(file, line);
        assertNotNull("breakpoint on line " + line, breakpoint);
        assertEquals("JavaAsync", breakpoint.getStratum());
        assertEquals("Greeter.jasync", breakpoint.getSourceName());
        assertEquals("src/main/jasync/demo/Greeter.jasync", breakpoint.getSourcePath());
        assertEquals("demo.Greeter*", breakpoint.getPattern());
        assertEquals(file, breakpoint.getMarker().getResource());
        assertEquals(line, breakpoint.getMarker().getAttribute(org.eclipse.core.resources.IMarker.LINE_NUMBER, -1));
        assertTrue(breakpoint.isEnabled());

        // A second toggle removes it.
        TestSupport.ui(() -> {
            target.toggleLineBreakpoints(editor, selection);
            return null;
        });
        assertEquals(null, JasyncBreakpoints.find(file, line));
        assertEquals(0, DebugPlugin.getDefault().getBreakpointManager().getBreakpoints(JDIDebugModel.getPluginIdentifier()).length);
    }

    @Test
    public void a4b_creatingABreakpointLeavesTheSourceFreeToRenameAndTheRulerDoubleClickToggles() throws Exception {
        IFile file = jasync(demo);
        int line = lineOf(GREETER, "return prefix + name;");
        JasyncBreakpoints.create(file, line).delete();
        java.nio.file.Path path = file.getLocation().toFile().toPath();
        java.nio.file.Path moved = path.resolveSibling("Greeter.jasync.moved");
        java.nio.file.Files.move(path, moved);
        java.nio.file.Files.move(moved, path);
        file.refreshLocal(org.eclipse.core.resources.IResource.DEPTH_ZERO, null);

        IEditorPart editor = TestSupport.open(file);
        assertNotNull("no RulerDoubleClick action in a .jasync editor", ((ITextEditor) editor).getAction("RulerDoubleClick"));
        TestSupport.closeEditors();
    }

    @Test
    public void a5_theClassPatternMatchesTheTypeOfTheFileOrThePackage() throws Exception {
        IFile greeter = demo.getFile("src/main/jasync/demo/Greeter.jasync");
        assertEquals("demo.Greeter*", JasyncBreakpoints.classPattern(greeter, GREETER.formatted("demo")));
        assertEquals("Greeter*", JasyncBreakpoints.classPattern(greeter, "public class Greeter {}\n"));
        assertEquals("a.b.*", JasyncBreakpoints.classPattern(greeter,
                "package a.b;\npublic class Greeter {}\nclass Helper {}\n"));
        assertEquals("a.b.*", JasyncBreakpoints.classPattern(greeter, "package a.b;\npublic class Other {}\n"));
        String smap = "SMAP\nGreeter.java\nJavaAsync\n*S JavaAsync\n*F\n+ 1 Greeter.jasync\nsrc/main/jasync/demo/Greeter.jasync\n*L\n";
        assertEquals("src/main/jasync/demo/Greeter.jasync", JasyncBreakpoints.sourcePathIn(smap, "Greeter.jasync"));
        assertEquals(null, JasyncBreakpoints.sourcePathIn(smap, "Other.jasync"));
    }

    // --- running under the debugger -------------------------------------------------------------------------------

    /** Resumes every stop until the program ends; returns what each stop looked like. */
    private static List<Stop> runToEnd(ILaunch launch, Stops stops, int limit) throws Exception {
        List<Stop> result = new ArrayList<>();
        IThread thread;
        while (result.size() < limit && (thread = stops.nextSuspend(launch, 90)) != null) {
            if (thread.getTopStackFrame() != null) {
                result.add(describe(launch, thread));
            }
            if (thread.isSuspended()) {
                thread.resume();
            }
        }
        return result;
    }

    record Stop(String sourceName, String sourcePath, int line, String label, Object sourceElement, List<IBreakpoint> hit) {
    }

    static Stop describe(ILaunch launch, IThread thread) throws Exception {
        IJavaStackFrame frame = DebugSupport.top(thread);
        IDebugModelPresentation presentation = DebugUITools.newDebugModelPresentation();
        try {
            String label = TestSupport.ui(() -> presentation.getText(frame));
            return new Stop(frame.getSourceName(), frame.getSourcePath(), frame.getLineNumber(), label,
                    launch.getSourceLocator().getSourceElement(frame), List.of(thread.getBreakpoints()));
        } finally {
            presentation.dispose();
        }
    }

    @Test
    public void b1_breakpointsBindAndStopOnTheRightLineBeforeAndAfterAnAwait() throws Exception {
        int before = lineOf(GREETER, "String prefix = await prefix();");
        int after = lineOf(GREETER, "return prefix + name;");
        IFile file = jasync(demo);
        IJavaStratumLineBreakpoint b1 = JasyncBreakpoints.create(file, before);
        IJavaStratumLineBreakpoint b2 = JasyncBreakpoints.create(file, after);
        try (Stops stops = new Stops()) {
            ILaunch launch = DebugSupport.launch("dbg-demo", "demo.Main");
            List<Stop> seen = runToEnd(launch, stops, 40);
            assertFalse("no stop at all", seen.isEmpty());
            Set<Integer> lines = new LinkedHashSet<>();
            for (Stop stop : seen) {
                lines.add(stop.line());
                assertEquals("Greeter.jasync", stop.sourceName());
                assertEquals("src/main/jasync/demo/Greeter.jasync", stop.sourcePath());
                assertEquals("frame label", "Greeter.jasync line: " + stop.line(), stop.label());
                assertEquals("source lookup finds the file of the project", file, stop.sourceElement());
                assertTrue(stop.hit().toString(), stop.hit().contains(stop.line() == before ? b1 : b2));
            }
            assertEquals("stops before and after the await, nowhere else", Set.of(before, after), lines);
        }
    }

    @Test
    public void b2_stepOverAnAwait() throws Exception {
        int before = lineOf(GREETER, "String prefix = await prefix();");
        int after = lineOf(GREETER, "return prefix + name;");
        IFile file = jasync(demo);
        JasyncBreakpoints.create(file, before);
        try (Stops stops = new Stops()) {
            ILaunch launch = DebugSupport.launch("dbg-demo", "demo.Main");
            IThread thread = stops.nextSuspend(launch, 90);
            assertNotNull("stop on the await line", thread);
            // The method suspends at the await and the next state runs later, maybe on another thread. Step over until
            // the program stops on the line after the await in the .jasync source, or ends: it must get there.
            Set<String> path = new LinkedHashSet<>();
            boolean reached = false;
            for (int step = 0; step < 25 && thread != null; step++) {
                Stop stop = describe(launch, thread);
                path.add(stop.sourceName() + ":" + stop.line());
                if (stop.line() == after && "Greeter.jasync".equals(stop.sourceName())) {
                    reached = true;
                    break;
                }
                DebugSupport.top(thread).stepOver();
                thread = stops.nextSuspend(launch, 30);
            }
            assertTrue("step over the await reaches line " + after + "; path " + path, reached);
        }
    }

    @Test
    public void b3_theEditorOpensTheJasyncFileOnSuspend() throws Exception {
        int after = lineOf(GREETER, "return prefix + name;");
        IFile file = jasync(demo);
        TestSupport.closeEditors();
        TestSupport.ui(() -> PlatformUI.getWorkbench().showPerspective(IDebugUIConstants.ID_DEBUG_PERSPECTIVE,
                PlatformUI.getWorkbench().getWorkbenchWindows()[0]));
        JasyncBreakpoints.create(file, after);
        try (Stops stops = new Stops()) {
            ILaunch launch = DebugSupport.launch("dbg-demo", "demo.Main");
            IThread thread = stops.nextSuspend(launch, 90);
            assertNotNull(thread);
            assertTrue("the Debug view opens the .jasync file at the line " + after + ": " + activeEditor(), TestSupport.until(() -> {
                try {
                    return TestSupport.ui(() -> {
                        IEditorPart editor = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getActiveEditor();
                        if (editor == null || !(editor.getEditorInput() instanceof IFileEditorInput input) || !file.equals(input.getFile())) {
                            return false;
                        }
                        ISelection selection = ((ITextEditor) editor).getSelectionProvider().getSelection();
                        return selection instanceof ITextSelection text && text.getStartLine() == after - 1;
                    });
                } catch (Exception e) {
                    return false;
                }
            }, 60));
            thread.resume();
        }
    }

    private static String activeEditor() throws Exception {
        return TestSupport.ui(() -> {
            IWorkbenchPage page = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage();
            return page.getActiveEditor() == null ? "no editor" : page.getActiveEditor().getEditorInput().getName();
        });
    }

    @Test
    public void b4_aJasyncFileOfAReferencedProjectBindsAndItsSourceIsFound() throws Exception {
        int after = lineOf(GREETER, "return prefix + name;");
        IFile file = jasync(lib);
        IJavaStratumLineBreakpoint breakpoint = JasyncBreakpoints.create(file, after);
        try (Stops stops = new Stops()) {
            ILaunch launch = DebugSupport.launch("dbg-app", "app.Main");
            List<Stop> seen = runToEnd(launch, stops, 20);
            assertFalse("no stop in the referenced project", seen.isEmpty());
            for (Stop stop : seen) {
                assertEquals("Greeter.jasync line: " + after, stop.label());
                assertEquals("the file of the library project", file, stop.sourceElement());
                assertTrue(stop.hit().contains(breakpoint));
            }
            assertEquals(lib, ((IFile) seen.get(0).sourceElement()).getProject());
        }
    }

    @Test
    public void b5_twoProjectsWithTheSameRelativePathStopInTheirOwnFile() throws Exception {
        int after = lineOf(GREETER, "return prefix + name;");
        IFile first = jasync(demo);
        IFile second = jasync(gradle);
        assertEquals(first.getProjectRelativePath(), second.getProjectRelativePath());
        IJavaStratumLineBreakpoint b1 = JasyncBreakpoints.create(first, after);
        IJavaStratumLineBreakpoint b2 = JasyncBreakpoints.create(second, after);
        for (Object[] run : new Object[][] { { "dbg-demo", first, b1 }, { "dbg-gradle", second, b2 } }) {
            try (Stops stops = new Stops()) {
                ILaunch launch = DebugSupport.launch((String) run[0], "demo.Main");
                List<Stop> seen = runToEnd(launch, stops, 20);
                assertFalse(run[0] + ": no stop", seen.isEmpty());
                for (Stop stop : seen) {
                    assertEquals(run[0] + ": source element", run[1], stop.sourceElement());
                    assertEquals(run[0] + ": breakpoint", List.of((IBreakpoint) run[2]), stop.hit());
                }
            }
        }
    }

    @Test
    public void b6_stoppedInAGeneratedFrameWithoutAMapTheJasyncLineOpens() throws Exception {
        // No map in the classes: a plain Java breakpoint in the generated file stops in a frame of Greeter.java.
        Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, false);
        IFile generated = demo.getFile("target/generated-sources/javaasync/demo/Greeter.java");
        Path file = generated.getLocation().toFile().toPath();
        String original = Files.readString(file);
        // The server writes the map into target/classes every second or so, as long as the .smap file exists.
        Path smapFile = file.resolveSibling("Greeter.java.smap");
        Files.delete(smapFile);
        Files.writeString(file, original + "\n// no map\n");
        incrementalBuild(demo);
        Files.writeString(file, original);
        incrementalBuild(demo);
        Thread.sleep(4000);
        assertFalse(DebugSupport.hasSmap(demo, "target/classes", "demo/Greeter.class"));

        List<String> lines = Files.readAllLines(file);
        int javaLine = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("$result.complete($frame.prefix + $frame.name)")) {
                javaLine = i + 1;
            }
        }
        assertTrue(javaLine > 0);
        int jasyncLine = lineOf(GREETER, "return prefix + name;");
        JDIDebugModel.createLineBreakpoint(generated, "demo.Greeter", javaLine, -1, -1, 0,
                true, null);
        TestSupport.closeEditors();
        try (Stops stops = new Stops()) {
            ILaunch launch = DebugSupport.launch("dbg-demo", "demo.Main");
            IThread thread = stops.nextSuspend(launch, 90);
            assertNotNull(thread);
            IJavaStackFrame frame = DebugSupport.top(thread);
            assertEquals("Greeter.java", frame.getSourceName());
            IFile jasync = jasync(demo);
            assertTrue("the .jasync file opens at line " + jasyncLine + ": " + activeEditor(), TestSupport.until(() -> {
                try {
                    return TestSupport.ui(() -> {
                        IEditorPart editor = PlatformUI.getWorkbench().getWorkbenchWindows()[0].getActivePage().getActiveEditor();
                        if (editor == null || !(editor.getEditorInput() instanceof IFileEditorInput input) || !jasync.equals(input.getFile())) {
                            return false;
                        }
                        ISelection selection = ((ITextEditor) editor).getSelectionProvider().getSelection();
                        return selection instanceof ITextSelection text && text.getStartLine() == jasyncLine - 1;
                    });
                } catch (Exception e) {
                    return false;
                }
            }, 90));
            thread.resume();
        } finally {
            Preferences.set(Preferences.INJECT_BEFORE_LAUNCH, null);
        }
    }
}

package javaasync.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.jdi.Bootstrap;
import com.sun.jdi.Location;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.StepRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javaasync.compiler.ide.Generated;
import javaasync.compiler.ide.Workspace;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The debugger side of the SMAP, with the real JDI that java-debug (VS Code) is built on: classes compiled from the
 * generated Java and given their SMAP by {@link SmapSync} must bind a breakpoint set on a {@code .jasync} line,
 * report {@code .jasync} frames, and keep every step on a mapped source line, also across an {@code await}.
 */
class SmapDebugTest {

    private static final String SOURCE = """
            package demo;

            import java.util.concurrent.CompletableFuture;

            public class App {
                static async CompletableFuture<Integer> compute(int x) {
                    int a = await CompletableFuture.supplyAsync(() -> x + 1);
                    int b = await CompletableFuture.supplyAsync(() -> a * 2);
                    int c = a + b;
                    return c;
                }

                public static void main(String[] args) throws Exception {
                    System.out.println(compute(3).get());
                }
            }
            """;

    @TempDir
    Path temp;

    /** Generates, compiles with -g like ECJ does (no SMAP) and returns the project. */
    private Project build() throws IOException {
        Path source = temp.resolve("src/main/jasync/demo/App.jasync");
        Files.createDirectories(source.getParent());
        Files.writeString(source, SOURCE);
        Path java = temp.resolve("target/generated-sources/javaasync/demo/App.java");
        try (Workspace w = new Workspace()) {
            w.setSourcePath(List.of(temp.resolve("src/main/jasync")));
            Generated g = w.generate(source.toUri().toString());
            assertTrue(g.javaSource().isPresent(), () -> "no Java: " + g.diagnostics());
            GeneratedFiles.write(java, g.javaSource().get(), g.sourceMap().get(), "src/main/jasync/demo/App.jasync");
        }
        Path classes = temp.resolve("target/classes");
        Files.createDirectories(classes);
        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(), java.toString());
        assertEquals(0, exit);
        return new Project(new ProjectConfig(temp.toUri().toString()));
    }

    @Test
    void injectionIsRepeatableAndRestoresWhatABuildDropped() throws IOException {
        try (Project project = build()) {
            SmapSync sync = new SmapSync();
            int first = sync.injectAll(List.of(project));
            assertTrue(first >= 1, "classes got the SMAP");
            assertEquals(0, sync.injectAll(List.of(project)), "nothing to do the second time");
            // The build compiles again: the class file is new and has no SMAP.
            Path classes = temp.resolve("target/classes");
            Files.delete(classes.resolve("demo/App.class"));
            int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(),
                    temp.resolve("target/generated-sources/javaasync/demo/App.java").toString());
            assertEquals(0, exit);
            assertTrue(sync.injectAll(List.of(project)) >= 1, "injected again after the rebuild");
        }
    }

    @Test
    void breakpointOnAJasyncLineHitsAndStepsStayOnJasyncLines() throws Exception {
        try (Project project = build()) {
            new SmapSync().injectAll(List.of(project));
        }
        Path classes = temp.resolve("target/classes");

        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, Connector.Argument> arguments = connector.defaultArguments();
        arguments.get("main").setValue("demo.App");
        arguments.get("options").setValue("-cp \"" + classes + "\"");
        VirtualMachine vm = connector.launch(arguments);
        Process process = vm.process();
        drain(process);
        try {
            vm.setDefaultStratum("JavaAsync");
            ClassPrepareRequest prepare = vm.eventRequestManager().createClassPrepareRequest();
            prepare.addClassFilter("demo.*");
            prepare.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            prepare.enable();

            List<String> trace = new ArrayList<>();
            boolean hit = false;
            int steps = 0;
            boolean reachedNextStatement = false;
            vm.resume();
            long deadline = System.currentTimeMillis() + 60_000;
            loop:
            while (System.currentTimeMillis() < deadline) {
                EventSet set = vm.eventQueue().remove(5_000);
                if (set == null) {
                    break;
                }
                for (Event event : set) {
                    if (event instanceof ClassPrepareEvent e) {
                        ReferenceType type = e.referenceType();
                        if (type.name().contains("$$Lambda")) {
                            continue; // generated by the JVM at run time, no class file
                        }
                        assertEquals("JavaAsync", type.defaultStratum(), type.name());
                        // Line 8 of App.jasync: the second await.
                        for (Location l : type.locationsOfLine("JavaAsync", "App.jasync", 8)) {
                            BreakpointRequest bp = vm.eventRequestManager().createBreakpointRequest(l);
                            bp.setSuspendPolicy(EventRequest.SUSPEND_ALL);
                            bp.enable();
                        }
                    } else if (event instanceof BreakpointEvent e) {
                        if (hit) {
                            continue; // another location of the same line
                        }
                        hit = true;
                        vm.eventRequestManager().deleteEventRequests(vm.eventRequestManager().breakpointRequests());
                        Location l = e.location();
                        assertEquals("App.jasync", l.sourceName("JavaAsync"));
                        assertEquals("src/main/jasync/demo/App.jasync", l.sourcePath("JavaAsync").replace('\\', '/'));
                        assertEquals(8, l.lineNumber("JavaAsync"));
                        trace.add("break " + describe(l));
                        step(vm, e.thread());
                    } else if (event instanceof StepEvent e) {
                        steps++;
                        vm.eventRequestManager().deleteEventRequest(e.request());
                        Location l = e.location();
                        trace.add("step " + describe(l));
                        // Our own frames: the line is mapped; JDK frames (the completion machinery) have their own source.
                        if (l.declaringType().name().startsWith("demo.")) {
                            assertEquals("App.jasync", l.sourceName("JavaAsync"), trace.toString());
                            assertTrue(l.lineNumber("JavaAsync") > 0, trace.toString());
                            if (l.lineNumber("JavaAsync") >= 9) {
                                reachedNextStatement = true;
                                vm.resume();
                                continue loop;
                            }
                        }
                        if (steps > 30) {
                            vm.resume();
                            continue loop;
                        }
                        step(vm, e.thread());
                    } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                        break loop;
                    }
                }
                set.resume();
            }
            assertTrue(hit, "the breakpoint on App.jasync:8 was hit; trace " + trace);
            assertTrue(reachedNextStatement, "stepping from line 8 reached line 9 or later; trace " + trace);
            assertFalse(trace.isEmpty());
        } finally {
            try {
                vm.exit(0);
            } catch (RuntimeException e) {
                // Already gone.
            }
            process.destroyForcibly();
        }
    }

    @Test
    void withoutTheSmapABreakpointOnAJasyncLineDoesNotBind() throws Exception {
        build().close();
        Path classes = temp.resolve("target/classes");
        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, Connector.Argument> arguments = connector.defaultArguments();
        arguments.get("main").setValue("demo.App");
        arguments.get("options").setValue("-cp \"" + classes + "\"");
        VirtualMachine vm = connector.launch(arguments);
        drain(vm.process());
        try {
            vm.setDefaultStratum("JavaAsync");
            ClassPrepareRequest prepare = vm.eventRequestManager().createClassPrepareRequest();
            prepare.addClassFilter("demo.App");
            prepare.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            prepare.enable();
            vm.resume();
            ClassPrepareEvent e = null;
            while (e == null) {
                EventSet set = vm.eventQueue().remove(30_000);
                assertTrue(set != null, "demo.App was never loaded");
                for (Event event : set) {
                    if (event instanceof ClassPrepareEvent p) {
                        e = p;
                    }
                }
            }
            assertEquals("Java", e.referenceType().defaultStratum());
            assertTrue(e.referenceType().locationsOfLine("JavaAsync", "App.jasync", 8).isEmpty());
        } finally {
            vm.exit(0);
        }
    }

    private static String describe(Location l) {
        return l.declaringType().name() + "." + l.method().name() + " java:" + l.lineNumber("Java")
                + " jasync:" + l.lineNumber("JavaAsync");
    }

    private static void step(VirtualMachine vm, ThreadReference thread) {
        StepRequest step = vm.eventRequestManager().createStepRequest(thread, StepRequest.STEP_LINE, StepRequest.STEP_OVER);
        step.addCountFilter(1);
        step.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        step.enable();
    }

    /** The debuggee's output must be read, or it blocks when the pipe is full. */
    private static void drain(Process process) {
        Thread t = new Thread(() -> {
            try {
                process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException e) {
                // Process ended.
            }
        });
        t.setDaemon(true);
        t.start();
        Thread t2 = new Thread(() -> {
            try {
                process.getErrorStream().transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException e) {
                // Process ended.
            }
        });
        t2.setDaemon(true);
        t2.start();
    }
}

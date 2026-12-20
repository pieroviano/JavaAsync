package javaasync.eclipse.tests;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.SmapBuilder;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.debug.core.DebugEvent;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.IDebugEventSetListener;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.core.model.IThread;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.debug.core.IJavaStackFrame;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;
import org.eclipse.jdt.launching.JavaRuntime;
import org.eclipse.jface.text.IDocument;
import org.eclipse.ui.IEditorPart;

/** Projects with .jasync files, generated Java, a Java build and launches under the debugger. */
final class DebugSupport {

    static final String GREETER = """
            package %s;

            import java.util.concurrent.CompletableFuture;

            public class Greeter {

                private async CompletableFuture<String> prefix() {
                    return await CompletableFuture.supplyAsync(() -> "Hello, ");
                }

                public async CompletableFuture<String> greetAsync(String name) {
                    String prefix = await prefix();
                    return prefix + name;
                }
            }
            """;

    static final String MAIN = """
            package %s;

            public class Main {
                public static void main(String[] args) throws Exception {
                    System.out.println(new %s.Greeter().greetAsync("Eclipse").get());
                }
            }
            """;

    static final String GENERATED = "target/generated-sources/javaasync";

    private DebugSupport() {
    }

    /** 1-based line of the first line that contains the text. */
    static int lineOf(String text, String needle) {
        int index = text.indexOf(needle);
        if (index < 0) {
            throw new IllegalArgumentException(needle);
        }
        return TestSupport.position(text, index).getLine() + 1;
    }

    /**
     * A Maven-layout Java project: Java in src/main/java, .jasync in src/main/jasync, generated Java in
     * target/generated-sources/javaasync, classes in {@code output}. {@code main} adds a Main class that calls Greeter
     * of the package {@code greeterPackage}; {@code required} are projects on its class path.
     */
    static IProject project(String name, String pkg, String greeterPackage, boolean main, String output, IProject... required)
            throws Exception {
        IProject project = org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot().getProject(name);
        project.create(null);
        project.open(null);
        IProjectDescription description = project.getDescription();
        description.setNatureIds(new String[] { JavaCore.NATURE_ID });
        project.setDescription(description, null);
        TestSupport.folder(project, "src/main/java");
        TestSupport.folder(project, GENERATED);
        TestSupport.folder(project, output);
        if (greeterPackage.equals(pkg)) {
            TestSupport.file(project, "src/main/jasync/" + pkg + "/Greeter.jasync", GREETER.formatted(pkg));
        }
        if (main) {
            TestSupport.file(project, "src/main/java/" + pkg + "/Main.java", MAIN.formatted(pkg, greeterPackage));
        }
        List<IClasspathEntry> entries = new ArrayList<>();
        entries.add(JavaCore.newSourceEntry(project.getFolder("src/main/java").getFullPath()));
        entries.add(JavaCore.newSourceEntry(project.getFolder(GENERATED).getFullPath()));
        entries.add(JavaRuntime.getDefaultJREContainerEntry());
        for (IProject other : required) {
            entries.add(JavaCore.newProjectEntry(other.getFullPath()));
        }
        IJavaProject java = JavaCore.create(project);
        java.setOption(JavaCore.COMPILER_COMPLIANCE, "25");
        java.setOption(JavaCore.COMPILER_SOURCE, "25");
        java.setOption(JavaCore.COMPILER_CODEGEN_TARGET_PLATFORM, "25");
        java.setRawClasspath(entries.toArray(IClasspathEntry[]::new), project.getFolder(output).getFullPath(), null);
        return project;
    }

    /** Has the server write the Java of every .jasync file of the workspace (the projects are its workspace folders). */
    static void generate(IFile anyJasync) throws Exception {
        IEditorPart editor = TestSupport.open(anyJasync);
        IDocument document = TestSupport.document(editor);
        JavaAsyncApi.GenerateAllResult result = TestSupport.ask(document, (w, s) -> ((JavaAsyncApi) s).generateAll());
        if (result == null || result.failed != 0 || result.generated == 0) {
            throw new AssertionError("generateAll: " + (result == null ? "no answer" : result.generated + " generated, "
                    + result.failed + " failed " + result.failedUris));
        }
    }

    /** Refreshes the project, builds it fully with the Java builder and the SMAP builder, returns the error markers. */
    static String build(IProject project) throws Exception {
        project.refreshLocal(IResource.DEPTH_INFINITE, null);
        project.build(IncrementalProjectBuilder.FULL_BUILD, new NullProgressMonitor());
        StringBuilder errors = new StringBuilder();
        for (IMarker m : project.findMarkers(IMarker.PROBLEM, true, IResource.DEPTH_INFINITE)) {
            if (m.getAttribute(IMarker.SEVERITY, 0) == IMarker.SEVERITY_ERROR) {
                errors.append(m.getResource().getFullPath()).append(": ").append(m.getAttribute(IMarker.MESSAGE, "")).append('\n');
            }
        }
        return errors.toString();
    }

    static boolean hasBuilder(IProject project) throws Exception {
        return javaasync.eclipse.SmapBuilderInstaller.hasBuilder(project);
    }

    /** True if the class file of the project's class has a SourceDebugExtension attribute with the JavaAsync stratum. */
    static boolean hasSmap(IProject project, String output, String classPath) throws Exception {
        Path file = project.getLocation().append(output).append(classPath).toFile().toPath();
        byte[] bytes = Files.readAllBytes(file);
        String text = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        return text.contains("SourceDebugExtension") && text.contains("JavaAsync");
    }

    static String builderId() {
        return SmapBuilder.ID;
    }

    /** The suspensions of the launches, in order. */
    static final class Stops implements IDebugEventSetListener, AutoCloseable {

        final BlockingQueue<DebugEvent> events = new LinkedBlockingQueue<>();

        Stops() {
            DebugPlugin.getDefault().addDebugEventListener(this);
        }

        @Override
        public void handleDebugEvents(DebugEvent[] set) {
            for (DebugEvent e : set) {
                events.add(e);
            }
        }

        /** The next suspended thread, or null if the program ended or nothing happened. */
        IThread nextSuspend(ILaunch launch, int seconds) throws Exception {
            long end = System.currentTimeMillis() + seconds * 1000L;
            while (System.currentTimeMillis() < end) {
                DebugEvent e = events.poll(500, TimeUnit.MILLISECONDS);
                if (e == null) {
                    if (launch.isTerminated()) {
                        return null;
                    }
                    continue;
                }
                if (e.getKind() == DebugEvent.SUSPEND && e.getSource() instanceof IThread thread && thread.getLaunch() == launch) {
                    return thread;
                }
                if (e.getKind() == DebugEvent.TERMINATE && e.getSource() == launch.getDebugTarget()) {
                    return null;
                }
            }
            return null;
        }

        @Override
        public void close() {
            DebugPlugin.getDefault().removeDebugEventListener(this);
        }
    }

    static ILaunch launch(String projectName, String mainType) throws Exception {
        ILaunchConfigurationType type = DebugPlugin.getDefault().getLaunchManager()
                .getLaunchConfigurationType(IJavaLaunchConfigurationConstants.ID_JAVA_APPLICATION);
        ILaunchConfigurationWorkingCopy copy = type.newInstance(null, "javaasync-test-" + projectName);
        copy.setAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, projectName);
        copy.setAttribute(IJavaLaunchConfigurationConstants.ATTR_MAIN_TYPE_NAME, mainType);
        return copy.doSave().launch(ILaunchManager.DEBUG_MODE, new NullProgressMonitor());
    }

    static IJavaStackFrame top(IThread thread) throws Exception {
        return (IJavaStackFrame) thread.getTopStackFrame();
    }

}

package javaasync.eclipse;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceProxy;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.IVMInstall;
import org.eclipse.jdt.launching.JavaRuntime;
import org.eclipse.lsp4e.LSPEclipseUtils;

/**
 * What the language server needs to know about a JDT project, as {@code projectLayout.ts} and {@code projects.ts} of the
 * VS Code extension send it: the class path, the Java source folders, the generated folders and the output folders,
 * all from JDT's resolved class path.
 */
public final class ProjectLayout {

    /** Where the Maven plugin writes the generated main sources (the Gradle plugin writes below {@code build/}). */
    public static final String MAIN_GENERATED = "generated-sources/javaasync";
    public static final String TEST_GENERATED = "generated-test-sources/javaasync";

    private static final Set<String> SKIPPED_FOLDERS = Set.of("target", "build", "bin", "out", "node_modules", ".git");

    private ProjectLayout() {
    }

    public static boolean isMainGenerated(IPath path) {
        return endsWith(path, MAIN_GENERATED);
    }

    public static boolean isTestGenerated(IPath path) {
        return endsWith(path, TEST_GENERATED);
    }

    private static boolean endsWith(IPath path, String suffix) {
        String text = path.toString();
        return text.equals(suffix) || text.endsWith("/" + suffix);
    }

    /** True for a project with a Maven or Gradle build file: that build, not this plugin, sets up its source folders. */
    public static boolean isManaged(IProject project) {
        return project.getFile("pom.xml").exists() || isGradle(project);
    }

    /** True for a Gradle project that is not also a Maven one. */
    public static boolean isGradle(IProject project) {
        if (project.getFile("pom.xml").exists()) {
            return false;
        }
        for (String name : new String[] { "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts" }) {
            if (project.getFile(name).exists()) {
                return true;
            }
        }
        return false;
    }

    /** The open Java projects of the workspace that contain {@code .jasync} files. */
    public static List<IJavaProject> jasyncProjects() {
        List<IJavaProject> result = new ArrayList<>();
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            try {
                if (project.isOpen() && project.hasNature(JavaCore.NATURE_ID) && hasJasync(project)) {
                    result.add(JavaCore.create(project));
                }
            } catch (CoreException e) {
                // The project is closed or gone: it has nothing to send.
            }
        }
        return result;
    }

    /** True if the project has a {@code .jasync} file outside build output folders. */
    public static boolean hasJasync(IProject project) {
        boolean[] found = { false };
        try {
            project.accept((IResourceProxy proxy) -> {
                if (found[0]) {
                    return false;
                }
                if (proxy.getType() == IResource.FILE) {
                    found[0] = proxy.getName().endsWith(".jasync");
                    return false;
                }
                return proxy.getType() == IResource.PROJECT || !SKIPPED_FOLDERS.contains(proxy.getName());
            }, IResource.NONE);
        } catch (CoreException e) {
            return false;
        }
        return found[0];
    }

    /** The Java release of the project: its compiler compliance, "17" for "17" and "8" for "1.8". Never a default. */
    public static String release(IJavaProject project) {
        String compliance = project.getOption(JavaCore.COMPILER_COMPLIANCE, true);
        return compliance != null && compliance.startsWith("1.") ? compliance.substring(2) : compliance;
    }

    /** The message for the server: the layout of one project. */
    public static JavaAsyncApi.ProjectConfig layout(IJavaProject java) throws CoreException {
        IProject project = java.getProject();
        URI uri = LSPEclipseUtils.toUri(project);
        JavaAsyncApi.ProjectConfig config = new JavaAsyncApi.ProjectConfig(uri == null ? project.getLocationURI().toString() : uri.toString());
        config.release = release(java);
        config.classPath = new ArrayList<>(classPath(java));

        List<String> sources = new ArrayList<>();
        for (IClasspathEntry entry : java.getResolvedClasspath(true)) {
            if (entry.getEntryKind() != IClasspathEntry.CPE_SOURCE) {
                continue;
            }
            String location = location(entry.getPath());
            if (location == null) {
                continue;
            }
            sources.add(location);
            if (isMainGenerated(entry.getPath())) {
                config.generatedRoot = location;
            } else if (isTestGenerated(entry.getPath())) {
                config.testGeneratedRoot = location;
            }
        }
        if (!sources.isEmpty()) {
            config.javaSourceRoots = sources;
        }
        if (config.generatedRoot == null && config.testGeneratedRoot == null && isGradle(project) && project.getLocation() != null) {
            // Not a source folder (yet): the Gradle plugin writes below build/, not target/.
            File base = project.getLocation().toFile();
            config.generatedRoot = new File(base, "build/" + MAIN_GENERATED).getPath();
            config.testGeneratedRoot = new File(base, "build/" + TEST_GENERATED).getPath();
        }
        List<String> outputs = outputFolders(java);
        if (!outputs.isEmpty()) {
            config.outputFolders = outputs;
        }
        return config;
    }

    /** The class output folders of the project itself: its default one and those of source folders. */
    public static List<String> outputFolders(IJavaProject java) throws CoreException {
        Set<String> result = new LinkedHashSet<>();
        addOutputs(java, result);
        return new ArrayList<>(result);
    }

    private static void addOutputs(IJavaProject java, Set<String> result) throws CoreException {
        add(result, location(java.getOutputLocation()));
        for (IClasspathEntry entry : java.getRawClasspath()) {
            if (entry.getEntryKind() == IClasspathEntry.CPE_SOURCE && entry.getOutputLocation() != null) {
                add(result, location(entry.getOutputLocation()));
            }
        }
    }

    /**
     * What the sources are analyzed against, as the "test" scope of redhat.java's {@code getClasspaths}: the output
     * folders of the project and of the projects it depends on, and every library, without the JRE (the server runs
     * on its own JDK).
     */
    public static List<String> classPath(IJavaProject java) throws CoreException {
        Set<String> result = new LinkedHashSet<>();
        File jre = jreHome(java);
        collect(java, result, new HashSet<>(), true, jre);
        return new ArrayList<>(result);
    }

    private static void collect(IJavaProject java, Set<String> result, Set<String> visited, boolean own, File jre)
            throws CoreException {
        if (!visited.add(java.getElementName())) {
            return;
        }
        addOutputs(java, result);
        for (IClasspathEntry entry : java.getResolvedClasspath(true)) {
            // A dependency passes on only what it exports.
            if (!own && !entry.isExported()) {
                continue;
            }
            switch (entry.getEntryKind()) {
                case IClasspathEntry.CPE_LIBRARY -> {
                    String location = location(entry.getPath());
                    if (location != null && !isInside(new File(location), jre)) {
                        result.add(location);
                    }
                }
                case IClasspathEntry.CPE_PROJECT -> {
                    IProject referenced = ResourcesPlugin.getWorkspace().getRoot().getProject(entry.getPath().lastSegment());
                    if (referenced.isOpen() && referenced.hasNature(JavaCore.NATURE_ID)) {
                        collect(JavaCore.create(referenced), result, visited, false, jre);
                    }
                }
                default -> {
                }
            }
        }
    }

    private static File jreHome(IJavaProject java) {
        try {
            IVMInstall vm = JavaRuntime.getVMInstall(java);
            return vm == null ? null : vm.getInstallLocation();
        } catch (CoreException e) {
            return null;
        }
    }

    private static boolean isInside(File file, File home) {
        return home != null && file.toPath().toAbsolutePath().normalize().startsWith(home.toPath().toAbsolutePath().normalize());
    }

    private static void add(Set<String> result, String location) {
        if (location != null) {
            result.add(location);
        }
    }

    /** The file system path of a class path path: a workspace path (a folder or file of a project) or a file system path. */
    static String location(IPath path) {
        if (path == null) {
            return null;
        }
        var root = ResourcesPlugin.getWorkspace().getRoot();
        IResource resource = path.segmentCount() == 1 ? root.getProject(path.segment(0)) : root.findMember(path);
        if (resource == null && path.segmentCount() > 1 && root.getProject(path.segment(0)).exists()) {
            // A folder that is not there yet (a generated folder, an output folder before the first build).
            resource = root.getFolder(path);
        }
        if (resource != null && resource.getLocation() != null) {
            return resource.getLocation().toOSString();
        }
        return path.toFile().isAbsolute() && path.toFile().exists() ? path.toOSString() : null;
    }
}

package javaasync.eclipse;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;

/**
 * Writes the SMAP of every generated Java file ({@code Name.java.smap} next to it) into the class files that the Java
 * build compiled from it, so that the debugger can map them to the {@code .jasync} source. ECJ writes class files
 * without the map and writes them again whenever it recompiles; the {@link SmapBuilder} calls this after each build.
 *
 * <p>The folders come from JDT, not from a convention: a generated source folder, and the output folder that JDT
 * compiles it to (its own, or the project's). m2e uses {@code target/classes}, Buildship {@code bin/main}.
 * The class files are changed by {@code javaasync.smap.SmapInjector} of the language server jar, which this loads
 * on its own class loader: the server jar also holds ASM.
 */
public final class SmapInjection {

    private static final String SMAP_SUFFIX = ".java.smap";

    private static volatile Method injectInto;

    private SmapInjection() {
    }

    /** Returns the number of class files that got a new map. */
    public static int inject(IProject project) throws CoreException, IOException {
        IJavaProject java = JavaCore.create(project);
        if (!java.exists()) {
            return 0;
        }
        int changed = 0;
        for (Folders folders : folders(java)) {
            for (Path smapFile : smapFiles(folders.source())) {
                changed += injectOne(folders, smapFile);
            }
        }
        return changed;
    }

    /** A source folder with the folder that its classes are compiled to, both as file system paths. */
    public record Folders(Path source, Path output) {
    }

    /** The source folders of the project (on disk) and the output folder of each, as JDT has them now. */
    public static List<Folders> folders(IJavaProject java) throws CoreException {
        List<Folders> result = new ArrayList<>();
        for (IClasspathEntry entry : java.getRawClasspath()) {
            if (entry.getEntryKind() != IClasspathEntry.CPE_SOURCE) {
                continue;
            }
            IPath output = entry.getOutputLocation() != null ? entry.getOutputLocation() : java.getOutputLocation();
            Path source = location(entry.getPath());
            Path out = location(output);
            if (source != null && out != null) {
                result.add(new Folders(source, out));
            }
        }
        return result;
    }

    /** The output folders of the project as file system paths, without duplicates. */
    public static List<Path> outputFolders(IJavaProject java) throws CoreException {
        return folders(java).stream().map(Folders::output).distinct().toList();
    }

    private static Path location(IPath workspacePath) {
        IResource resource = ResourcesPlugin.getWorkspace().getRoot().findMember(workspacePath);
        if (resource != null && resource.getLocation() != null) {
            return resource.getLocation().toFile().toPath();
        }
        // A folder that does not exist yet: resolve it through its project.
        IResource project = ResourcesPlugin.getWorkspace().getRoot().findMember(workspacePath.segment(0));
        if (project == null || project.getLocation() == null) {
            return null;
        }
        return project.getLocation().append(workspacePath.removeFirstSegments(1)).toFile().toPath();
    }

    private static List<Path> smapFiles(Path source) throws IOException {
        if (!Files.isDirectory(source)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(source)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(SMAP_SUFFIX)).toList();
        }
    }

    private static int injectOne(Folders folders, Path smapFile) throws IOException {
        String name = smapFile.getFileName().toString();
        String javaName = name.substring(0, name.length() - ".smap".length());
        Path relative = folders.source().relativize(smapFile).getParent();
        Path packageDir = relative == null ? folders.output() : folders.output().resolve(relative);
        if (!Files.isDirectory(packageDir)) {
            return 0;
        }
        String smap = Files.readString(smapFile, StandardCharsets.UTF_8);
        try {
            return ((List<?>) injector().invoke(null, packageDir, javaName, smap)).size();
        } catch (IllegalAccessException e) {
            throw new IOException(e);
        } catch (InvocationTargetException e) {
            // A class file that the build is writing at this moment: the next build injects again.
            JavaAsyncConsole.log("SMAP: " + javaName + " in " + packageDir + ": " + e.getCause());
            return 0;
        }
    }

    private static Method injector() throws IOException {
        Method method = injectInto;
        if (method == null) {
            synchronized (SmapInjection.class) {
                if (injectInto == null) {
                    URL jar = BundledServer.jar().toURI().toURL();
                    ClassLoader loader = new URLClassLoader(new URL[] { jar }, ClassLoader.getPlatformClassLoader());
                    try {
                        injectInto = loader.loadClass("javaasync.smap.SmapInjector")
                                .getMethod("injectInto", Path.class, String.class, String.class);
                    } catch (ReflectiveOperationException e) {
                        throw new IOException("javaasync.smap.SmapInjector is missing from the server jar", e);
                    }
                }
                method = injectInto;
            }
        }
        return method;
    }
}

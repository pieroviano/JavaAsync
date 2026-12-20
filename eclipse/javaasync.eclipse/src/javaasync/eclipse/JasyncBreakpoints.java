package javaasync.eclipse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.model.IBreakpoint;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.debug.core.IJavaStratumLineBreakpoint;
import org.eclipse.jdt.debug.core.JDIDebugModel;

/**
 * Breakpoints in {@code .jasync} files. The class files carry the line map of the generated Java file (JSR-45, stratum
 * {@code JavaAsync}), so a stratum breakpoint on the {@code .jasync} line binds to every generated location that the map
 * assigns to that line. One source line can therefore stop more than once: once per such location.
 */
public final class JasyncBreakpoints {

    public static final String STRATUM = "JavaAsync";

    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
    /** A top-level type: a declaration that starts in the first column, after modifiers. */
    private static final Pattern TOP_LEVEL_TYPE = Pattern.compile(
            "^(?:(?:public|protected|private|abstract|final|sealed|non-sealed|static|strictfp)\\s+)*"
                    + "(?:class|interface|enum|record|@interface)\\s+(\\w+)", Pattern.MULTILINE);

    private JasyncBreakpoints() {
    }

    public static boolean isJasync(IFile file) {
        return file != null && "jasync".equals(file.getFileExtension());
    }

    /** The existing stratum breakpoint on the line (1-based), or null. */
    public static IJavaStratumLineBreakpoint find(IFile file, int line) throws CoreException {
        for (IBreakpoint breakpoint : DebugPlugin.getDefault().getBreakpointManager()
                .getBreakpoints(JDIDebugModel.getPluginIdentifier())) {
            if (breakpoint instanceof IJavaStratumLineBreakpoint stratum && file.equals(stratum.getMarker().getResource())
                    && stratum.getLineNumber() == line) {
                return stratum;
            }
        }
        return null;
    }

    /** Removes the breakpoint on the line, or sets one. Returns true if one was set. */
    public static boolean toggle(IFile file, int line) throws CoreException, IOException {
        IJavaStratumLineBreakpoint existing = find(file, line);
        if (existing != null) {
            existing.delete();
            return false;
        }
        create(file, line);
        return true;
    }

    public static IJavaStratumLineBreakpoint create(IFile file, int line) throws CoreException, IOException {
        String text;
        try (java.io.InputStream in = file.getContents()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        return JDIDebugModel.createStratumBreakpoint(file, STRATUM, file.getName(), sourcePath(file),
                classPattern(file, text), line, -1, -1, 0, true, null);
    }

    /**
     * The class name pattern of the generated classes: the file's package and the class of the same name, with nested
     * and anonymous classes (the state machine's {@code $Frame} and lambdas). A file with several top-level types, or
     * none of its own name, matches the whole package; the map filters by source name.
     */
    public static String classPattern(IFile file, String text) {
        Matcher pkg = PACKAGE.matcher(text);
        String prefix = pkg.find() ? pkg.group(1) + "." : "";
        String base = file.getName().substring(0, file.getName().length() - ".jasync".length());
        List<String> types = new ArrayList<>();
        Matcher type = TOP_LEVEL_TYPE.matcher(text);
        while (type.find()) {
            types.add(type.group(1));
        }
        return types.size() == 1 && types.get(0).equals(base) ? prefix + base + "*" : prefix + "*";
    }

    /**
     * The path of the source as the map has it ({@code *F} section of the {@code .smap} next to the generated file):
     * relative to the project root, which is what source lookup resolves against the project. Falls back to the
     * project-relative path of the file when there is no map yet.
     */
    public static String sourcePath(IFile file) throws CoreException {
        String fallback = file.getProjectRelativePath().toString();
        IJavaProject java = JavaCore.create(file.getProject());
        if (!java.exists()) {
            return fallback;
        }
        String smapName = file.getName().substring(0, file.getName().length() - ".jasync".length()) + ".java.smap";
        for (SmapInjection.Folders folders : SmapInjection.folders(java)) {
            try (var walk = Files.walk(folders.source())) {
                for (Path smap : walk.filter(p -> p.getFileName().toString().equals(smapName)).toList()) {
                    String path = sourcePathIn(Files.readString(smap, StandardCharsets.UTF_8), file.getName());
                    if (path != null && path.endsWith(fallback)) {
                        return path;
                    }
                }
            } catch (IOException e) {
                // No generated folder yet.
            }
        }
        return fallback;
    }

    /** The second line of the file entry for {@code sourceName} in the {@code *F} section, or null. */
    public static String sourcePathIn(String smap, String sourceName) {
        String[] lines = smap.split("\r?\n");
        boolean files = false;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("*")) {
                files = lines[i].equals("*F");
            } else if (files && lines[i].startsWith("+ ") && lines[i].endsWith(" " + sourceName) && i + 1 < lines.length) {
                return lines[i + 1].trim();
            }
        }
        return null;
    }
}

package javaasync.eclipse;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.CoreException;

/**
 * Compares the JavaAsync version that a project's build uses with the compiler bundled in the plugin, with the rules
 * and texts of {@code versionCheck.ts} of the VS Code extension. Shown as warnings on the build file.
 */
public final class VersionCheck {

    /** The version a build file declares; {@code version} is null when the file does not say (inherited, unresolved). */
    public record BuildPluginVersion(String kind, String version) {
    }

    public record Mismatch(String kind, String project, String declared, String bundled) {
    }

    private static final Pattern COMMENT = Pattern.compile("<!--[\\s\\S]*?-->");
    private static final Pattern MAVEN_PLUGIN = Pattern.compile(
            "<plugin>(?:(?!</plugin>)[\\s\\S])*?<artifactId>\\s*javaasync-maven-plugin\\s*</artifactId>[\\s\\S]*?</plugin>");
    private static final Pattern NESTED = Pattern.compile("<(dependencies|executions|configuration)>[\\s\\S]*?</\\1>");
    private static final Pattern VERSION = Pattern.compile("<version>\\s*([^<\\s]+)\\s*</version>");
    private static final Pattern REFERENCE = Pattern.compile("^\\$\\{([^}]+)\\}$");
    private static final Pattern PROPERTIES = Pattern.compile("<properties>([\\s\\S]*?)</properties>");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*[\\s\\S]*?\\*/");
    private static final Pattern LINE_COMMENT = Pattern.compile("^\\s*//.*$", Pattern.MULTILINE);
    private static final Pattern GRADLE_PLUGIN = Pattern.compile(
            "id\\s*\\(?\\s*['\"]dev\\.javaasync['\"]\\s*\\)?(?:\\s*version\\s+['\"]([^'\"]+)['\"])?");

    private VersionCheck() {
    }

    /** The {@code javaasync-maven-plugin} version declared in a pom.xml, with {@code ${property}} resolved from its properties. */
    public static BuildPluginVersion mavenPluginVersion(String pom) {
        String text = COMMENT.matcher(pom).replaceAll("");
        Matcher plugin = MAVEN_PLUGIN.matcher(text);
        if (!plugin.find()) {
            return null;
        }
        // The version element that is a direct child, not one inside <dependencies> or <executions>.
        String body = NESTED.matcher(plugin.group()).replaceAll("");
        Matcher version = VERSION.matcher(body);
        return new BuildPluginVersion("maven", version.find() ? resolveProperty(version.group(1), text) : null);
    }

    private static String resolveProperty(String value, String pom) {
        Matcher reference = REFERENCE.matcher(value);
        if (!reference.matches()) {
            return value;
        }
        Matcher properties = PROPERTIES.matcher(pom);
        String block = properties.find() ? properties.group(1) : "";
        String name = Pattern.quote(reference.group(1));
        Matcher found = Pattern.compile("<" + name + ">\\s*([^<\\s]+)\\s*</" + name + ">").matcher(block);
        if (found.find() && !found.group(1).startsWith("${")) {
            return found.group(1);
        }
        return null;
    }

    /** The version of the {@code dev.javaasync} Gradle plugin in a build.gradle or build.gradle.kts {@code plugins { }} block. */
    public static BuildPluginVersion gradlePluginVersion(String build) {
        String text = LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(build).replaceAll("")).replaceAll("");
        Matcher declared = GRADLE_PLUGIN.matcher(text);
        return declared.find() ? new BuildPluginVersion("gradle", declared.group(1)) : null;
    }

    /** A mismatch when both versions are known and differ. The build tool decides what the build produces. */
    public static Mismatch compare(String project, BuildPluginVersion found, String bundled) {
        if (found == null || found.version() == null || bundled == null || bundled.equals("dev")
                || found.version().equals(bundled)) {
            return null;
        }
        return new Mismatch(found.kind(), project, found.version(), bundled);
    }

    public static String describe(Mismatch m) {
        String what = m.kind().equals("maven") ? "javaasync-maven-plugin" : "the dev.javaasync Gradle plugin";
        return "JavaAsync: " + m.project() + " builds with " + what + " " + m.declared()
                + ", but the plugin bundles compiler " + m.bundled()
                + ". The Java generated in the editor may differ from the Java of the build. Use the same version in both.";
    }

    /** The mismatches of the build files at the root of the projects, for the version of the bundled compiler. */
    public static Map<IFile, Mismatch> check(List<IProject> projects, String bundled) {
        Map<IFile, Mismatch> found = new LinkedHashMap<>();
        for (IProject project : projects) {
            for (String name : new String[] { "pom.xml", "build.gradle", "build.gradle.kts" }) {
                IFile file = project.getFile(name);
                if (!file.exists()) {
                    continue;
                }
                try {
                    String text;
                    try (java.io.InputStream in = file.getContents()) {
                        text = new String(in.readAllBytes(), charset(file));
                    }
                    BuildPluginVersion declared = name.equals("pom.xml") ? mavenPluginVersion(text) : gradlePluginVersion(text);
                    Mismatch mismatch = compare(project.getName(), declared, bundled);
                    if (mismatch != null) {
                        found.put(file, mismatch);
                    }
                } catch (CoreException | java.io.IOException e) {
                    JavaAsyncConsole.log("Version check: cannot read " + file.getFullPath() + ": " + e);
                }
            }
        }
        return found;
    }

    private static java.nio.charset.Charset charset(IFile file) {
        try {
            return java.nio.charset.Charset.forName(file.getCharset());
        } catch (Exception e) {
            return java.nio.charset.StandardCharsets.UTF_8;
        }
    }
}

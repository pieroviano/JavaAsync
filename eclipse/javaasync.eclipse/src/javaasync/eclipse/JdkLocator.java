package javaasync.eclipse;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds a Java runtime for the language server, like {@code jdk.ts} of the VS Code extension. The server needs Java 25
 * and the module {@code jdk.compiler}, and always runs as a separate process, never in Eclipse's own JVM.
 */
public final class JdkLocator {

    public static final int MIN_JAVA_VERSION = 25;

    public record Jdk(String home, String java, int version, String source) {
    }

    public record Candidate(String source, String home) {
    }

    public record Rejected(String source, String home, String reason) {
    }

    public record Resolution(Jdk jdk, List<Rejected> tried) {
    }

    private JdkLocator() {
    }

    /** The major version in a JAVA_VERSION value: "25.0.5" gives 25, "1.8.0_402" gives 8; -1 if unreadable. */
    public static int parseMajor(String value) {
        Matcher m = Pattern.compile("^(\\d+)(?:\\.(\\d+))?").matcher(value.trim());
        if (!m.find()) {
            return -1;
        }
        int first = Integer.parseInt(m.group(1));
        return first == 1 && m.group(2) != null ? Integer.parseInt(m.group(2)) : first;
    }

    private static String field(String text, String name) {
        Matcher m = Pattern.compile("^" + name + "=(?:\"([^\"]*)\"|(.*))$", Pattern.MULTILINE).matcher(text);
        if (!m.find()) {
            return null;
        }
        return (m.group(1) != null ? m.group(1) : m.group(2)).trim();
    }

    private static File executable(File home, String name) {
        boolean windows = File.separatorChar == '\\';
        return new File(new File(home, "bin"), name + (windows ? ".exe" : ""));
    }

    /** Checks that a folder is a runtime that can run the server: new enough and with the compiler module. */
    public static Object check(String home, String source, int minVersion) {
        File dir = new File(home);
        File java = executable(dir, "java");
        if (!java.isFile()) {
            return "no " + java.getParentFile().getName() + File.separator + java.getName() + " in it";
        }
        String text;
        try {
            text = Files.readString(new File(dir, "release").toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "no readable release file, so the Java version is unknown";
        }
        String versionText = field(text, "JAVA_VERSION");
        int version = versionText == null ? -1 : parseMajor(versionText);
        if (version < 0) {
            return "no readable release file, so the Java version is unknown";
        }
        if (version < minVersion) {
            return "Java " + version + " is too old, the server needs Java " + minVersion + " or later";
        }
        String modules = field(text, "MODULES");
        if (modules != null) {
            if (!Arrays.asList(modules.split("\\s+")).contains("jdk.compiler")) {
                return "it is a runtime without the jdk.compiler module (a JRE, not a JDK)";
            }
        } else if (!executable(dir, "javac").isFile()) {
            return "no javac in it: it is not a JDK";
        }
        return new Jdk(dir.getPath(), java.getPath(), version, source);
    }

    /** The first usable candidate, in the order given. {@code tried} tells why each of the others was not used. */
    public static Resolution resolve(List<Candidate> candidates, int minVersion) {
        List<Rejected> tried = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Candidate c : candidates) {
            if (c.home() == null || c.home().isBlank() || !seen.add(c.home().trim())) {
                continue;
            }
            Object result = check(c.home().trim(), c.source(), minVersion);
            if (result instanceof Jdk jdk) {
                return new Resolution(jdk, tried);
            }
            tried.add(new Rejected(c.source(), c.home().trim(), (String) result));
        }
        return new Resolution(null, tried);
    }

    /**
     * The runtime for the server, in this order: the preference, the JREs installed in Eclipse, {@code JAVA_HOME}, and
     * the runtime that runs Eclipse.
     */
    public static Resolution resolve() {
        List<Candidate> candidates = new ArrayList<>();
        candidates.add(new Candidate("the JavaAsync preference", Preferences.getString(Preferences.JDK_HOME)));
        candidates.addAll(InstalledJres.candidates());
        candidates.add(new Candidate("JAVA_HOME", System.getenv("JAVA_HOME")));
        candidates.add(new Candidate("the runtime of Eclipse", System.getProperty("java.home")));
        return resolve(candidates, MIN_JAVA_VERSION);
    }

    public static String describeFailure(List<Rejected> tried) {
        StringBuilder text = new StringBuilder("JavaAsync needs a JDK ").append(MIN_JAVA_VERSION)
                .append(" or later to run its language server.");
        if (tried.isEmpty()) {
            text.append(" None was configured or found.");
        } else {
            text.append(" Tried: ");
            for (int i = 0; i < tried.size(); i++) {
                Rejected r = tried.get(i);
                text.append(i > 0 ? "; " : "").append(r.source()).append(" (").append(r.home()).append("): ")
                        .append(r.reason());
            }
            text.append('.');
        }
        return text.append(" Set one in Window > Preferences > JavaAsync.").toString();
    }
}

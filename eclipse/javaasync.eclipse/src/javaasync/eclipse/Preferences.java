package javaasync.eclipse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.preferences.DefaultScope;
import org.eclipse.core.runtime.preferences.IEclipsePreferences;
import org.eclipse.core.runtime.preferences.InstanceScope;

/** The preferences of the plugin: the options of the VS Code extension (javaasync.*), with the same defaults. */
public final class Preferences {

    public static final String NODE = BundledServer.BUNDLE_ID;

    /** A JDK 25 or later that runs the language server; empty: look for one. */
    public static final String JDK_HOME = "jdk.home";
    /** Extra JVM arguments for the server, separated by spaces. */
    public static final String SERVER_VMARGS = "server.vmargs";
    /** Milliseconds between the last keystroke and the analysis. */
    public static final String SERVER_DEBOUNCE = "server.debounce";
    public static final String GENERATE_ON_SAVE = "generate.onSave";
    public static final String INJECT_BEFORE_LAUNCH = "debug.injectBeforeLaunch";
    /** auto, ask or never. */
    public static final String OPEN_SOURCE_WHEN_STOPPED = "debug.openSourceWhenStoppedInGenerated";
    public static final String ADD_TO_SOURCE_PATHS = "generatedFolder.addToSourcePaths";
    public static final String REDIRECT_GENERATED = "navigation.redirectGeneratedToSource";
    public static final String VERSION_CHECK = "versionCheck.enabled";
    /** off, messages or verbose. */
    public static final String TRACE_SERVER = "trace.server";

    public static final Map<String, Object> DEFAULTS = Map.ofEntries(
            Map.entry(JDK_HOME, ""),
            Map.entry(SERVER_VMARGS, ""),
            Map.entry(SERVER_DEBOUNCE, 300),
            Map.entry(GENERATE_ON_SAVE, true),
            Map.entry(INJECT_BEFORE_LAUNCH, true),
            Map.entry(OPEN_SOURCE_WHEN_STOPPED, "auto"),
            Map.entry(ADD_TO_SOURCE_PATHS, true),
            Map.entry(REDIRECT_GENERATED, true),
            Map.entry(VERSION_CHECK, true),
            Map.entry(TRACE_SERVER, "off"));

    private Preferences() {
    }

    /** Puts the defaults in the default scope. */
    static void initializeDefaults() {
        IEclipsePreferences node = DefaultScope.INSTANCE.getNode(NODE);
        DEFAULTS.forEach((key, value) -> {
            if (value instanceof Boolean b) {
                node.putBoolean(key, b);
            } else if (value instanceof Integer i) {
                node.putInt(key, i);
            } else {
                node.put(key, (String) value);
            }
        });
    }

    public static String getString(String key) {
        return Platform.getPreferencesService().getString(NODE, key, (String) DEFAULTS.get(key), null);
    }

    public static boolean getBoolean(String key) {
        return Platform.getPreferencesService().getBoolean(NODE, key, (Boolean) DEFAULTS.get(key), null);
    }

    public static int getInt(String key) {
        return Platform.getPreferencesService().getInt(NODE, key, (Integer) DEFAULTS.get(key), null);
    }

    /** Sets a value for the user; null removes it, so the default applies again. */
    public static void set(String key, Object value) {
        IEclipsePreferences node = InstanceScope.INSTANCE.getNode(NODE);
        if (value == null) {
            node.remove(key);
        } else if (value instanceof Boolean b) {
            node.putBoolean(key, b);
        } else if (value instanceof Integer i) {
            node.putInt(key, i);
        } else {
            node.put(key, value.toString());
        }
    }

    /** Splits JVM arguments at spaces; double quotes keep an argument with spaces together. */
    public static List<String> splitArguments(String text) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        for (char c : text.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
                any = true;
            } else if (Character.isWhitespace(c) && !quoted) {
                if (any) {
                    result.add(current.toString());
                    current.setLength(0);
                    any = false;
                }
            } else {
                current.append(c);
                any = true;
            }
        }
        if (any) {
            result.add(current.toString());
        }
        return result;
    }
}

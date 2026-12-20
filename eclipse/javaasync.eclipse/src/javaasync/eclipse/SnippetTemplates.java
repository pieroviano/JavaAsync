package javaasync.eclipse;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.core.runtime.Platform;
import org.eclipse.jface.text.templates.Template;

/**
 * The code templates of the editor: the snippets of the VS Code extension ({@code vscode/snippets}), converted from the
 * snippet syntax ({@code ${1:default}}, {@code $0}) to the one of Eclipse templates ({@code ${default}}, {@code ${cursor}}).
 */
public final class SnippetTemplates {

    public static final String CONTEXT_TYPE_ID = "javaasync.eclipse.templates";
    public static final String SNIPPETS_PATH = "snippets/jasync.code-snippets.json";
    /** A variable without a default: the user fills it in. */
    public static final String EMPTY_VARIABLE = "javaasync_empty";

    private static final Pattern SNIPPET = Pattern
            .compile("\\$\\{(\\d+)(?::([^}]*)|\\|([^}|]*(?:,[^}|]*)*)\\|)?\\}|\\$(\\d+)|\\$");
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_]*");

    private SnippetTemplates() {
    }

    /** All the templates of the bundled snippet file. */
    public static List<Template> load() {
        URL url = Platform.getBundle(BundledServer.BUNDLE_ID).getEntry(SNIPPETS_PATH);
        if (url == null) {
            JavaAsyncConsole.log("The snippet file " + SNIPPETS_PATH + " is missing from the plugin.");
            return List.of();
        }
        try (Reader reader = new InputStreamReader(url.openStream(), StandardCharsets.UTF_8)) {
            return parse(JsonParser.parseReader(reader).getAsJsonObject());
        } catch (IOException | RuntimeException e) {
            JavaAsyncConsole.log("The snippets could not be read: " + e);
            return List.of();
        }
    }

    static List<Template> parse(JsonObject snippets) {
        List<Template> templates = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : snippets.entrySet()) {
            JsonObject snippet = entry.getValue().getAsJsonObject();
            JsonElement body = snippet.get("body");
            String text;
            if (body.isJsonArray()) {
                List<String> lines = new ArrayList<>();
                body.getAsJsonArray().forEach(line -> lines.add(line.getAsString()));
                text = String.join("\n", lines);
            } else {
                text = body.getAsString();
            }
            String description = snippet.has("description") ? snippet.get("description").getAsString() : entry.getKey();
            templates.add(new Template(snippet.get("prefix").getAsString(), description, CONTEXT_TYPE_ID,
                    convert(text), true));
        }
        return templates;
    }

    /** A snippet body in the syntax of Eclipse templates. */
    public static String convert(String snippet) {
        Map<String, String> names = new HashMap<>();
        Matcher m = SNIPPET.matcher(snippet);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String replacement;
            String number = m.group(1) != null ? m.group(1) : m.group(4);
            if (number == null) {
                replacement = "\\$\\$";
            } else if (number.equals("0")) {
                replacement = "\\${cursor}";
            } else {
                String text = m.group(2);
                if (m.group(3) != null) {
                    text = m.group(3).split(",", 2)[0];
                }
                String name = names.get(number);
                if (name == null) {
                    name = text == null || text.isEmpty() ? EMPTY_VARIABLE + "_" + number : variableName(text, number);
                    // Two placeholders with the same text must stay two variables.
                    while (names.containsValue(name)) {
                        name = name + "_" + number;
                    }
                    names.put(number, name);
                }
                replacement = name.startsWith(EMPTY_VARIABLE) ? "\\${" + name + ":" + EMPTY_VARIABLE + "}"
                        : "\\${" + name + "}";
            }
            m.appendReplacement(out, replacement);
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String variableName(String text, String number) {
        return IDENTIFIER.matcher(text).matches() ? text : "value" + number;
    }
}

package javaasync.lsp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;
import javaasync.compiler.SourceMap;

/**
 * Reads and writes the generated files: {@code Name.java}, its source map {@code Name.java.jasyncmap} and the
 * SMAP text {@code Name.java.smap}. The names and contents are the ones the Maven plugin uses.
 */
final class GeneratedFiles {

    static final String MAP_SUFFIX = ".jasyncmap";
    static final String SMAP_SUFFIX = ".smap";
    private static final String MARKER = "@javaasync-generated";

    private GeneratedFiles() {
    }

    static Path sibling(Path java, String suffix) {
        return java.resolveSibling(java.getFileName() + suffix);
    }

    /** Writes the three files; a file whose content is unchanged is not touched, so that nothing rebuilds for nothing. */
    static void write(Path java, String javaText, SourceMap map, String projectPath) throws IOException {
        writeIfChanged(java, javaText);
        writeIfChanged(sibling(java, MAP_SUFFIX), map.toJson());
        writeIfChanged(sibling(java, SMAP_SUFFIX), map.toSmap(projectPath));
    }

    static void delete(Path java, Path generatedRoot) throws IOException {
        Files.deleteIfExists(java);
        Files.deleteIfExists(sibling(java, MAP_SUFFIX));
        Files.deleteIfExists(sibling(java, SMAP_SUFFIX));
        for (Path dir = java.getParent(); dir != null && !dir.equals(generatedRoot) && dir.startsWith(generatedRoot);
             dir = dir.getParent()) {
            try (Stream<Path> children = Files.list(dir)) {
                if (children.findAny().isPresent()) {
                    return;
                }
            }
            Files.delete(dir);
        }
    }

    /** True for a file that JavaAsync wrote: its first lines carry the marker. */
    static boolean isGenerated(Path java) {
        try (Stream<String> lines = Files.lines(java, StandardCharsets.UTF_8)) {
            return lines.limit(3).anyMatch(l -> l.contains(MARKER));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** All generated Java files below a root. */
    static java.util.List<Path> find(Path generatedRoot) {
        if (!Files.isDirectory(generatedRoot)) {
            return java.util.List.of();
        }
        try (Stream<Path> walk = Files.walk(generatedRoot)) {
            return walk.filter(p -> p.toString().endsWith(".java") && Files.isRegularFile(p) && isGenerated(p)).toList();
        } catch (IOException e) {
            return java.util.List.of();
        }
    }

    /** The source map next to a generated file, if there is a readable one. */
    static Optional<SourceMap> readMap(Path java) {
        Path file = sibling(java, MAP_SUFFIX);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray array = json.getAsJsonArray("lines");
            int[] lines = new int[array.size()];
            int i = 0;
            for (JsonElement e : array) {
                lines[i++] = e.getAsInt();
            }
            return Optional.of(SourceMap.of(json.get("source").getAsString(), json.get("generated").getAsString(), lines));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static void writeIfChanged(Path file, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (Files.isRegularFile(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes)) {
            return;
        }
        createFolders(file.getParent(), FOLDER_PAUSE_MILLIS);
        Files.write(file, bytes);
    }

    /**
     * On Linux, VS Code's recursive file watcher (inotify) starts watching a new folder only after it is told that the
     * folder exists. Folders created before that, and everything written into them, are never reported, so the Java
     * extension would not see the generated files change (CI showed {@code [ADDED] target/generated-sources} and
     * nothing below it). New folders are therefore created one at a time, with a pause after each. Other systems
     * watch recursively in the kernel and need no pause.
     */
    static final long FOLDER_PAUSE_MILLIS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux") ? 250 : 0;

    /** Creates {@code dir} and its missing parents, outermost first, pausing after each one; returns how many it created. */
    static int createFolders(Path dir, long pauseMillis) throws IOException {
        java.util.ArrayDeque<Path> missing = new java.util.ArrayDeque<>();
        for (Path d = dir.toAbsolutePath(); d != null && !Files.isDirectory(d); d = d.getParent()) {
            missing.push(d);
        }
        int created = 0;
        for (Path d : missing) {
            Files.createDirectories(d);
            created++;
            if (pauseMillis > 0) {
                try {
                    Thread.sleep(pauseMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while creating " + d, e);
                }
            }
        }
        return created;
    }
}

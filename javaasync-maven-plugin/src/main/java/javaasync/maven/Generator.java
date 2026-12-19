package javaasync.maven;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.stream.Stream;
import javaasync.compiler.CompilationResult;
import javaasync.compiler.CompilerOptions;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.JavaAsyncCompiler;
import javaasync.compiler.SourceFile;

/**
 * Translates the {@code .jasync} files of one source directory, and only when something changed: a source, the class
 * path, the Java sources that the sources use, or the plugin itself. What was generated is recorded in a state file,
 * so that outputs of removed sources are deleted.
 *
 * <p>Next to each {@code Name.java} it writes {@code Name.java.jasyncmap} (the source map as JSON, for tools) and
 * {@code Name.java.smap} (the JSR-45 text that {@code inject-smap} writes into the class files).
 */
final class Generator {

    static final String MAP_SUFFIX = ".jasyncmap";
    static final String SMAP_SUFFIX = ".smap";
    private static final String SOURCE_EXTENSION = ".jasync";

    /**
     * @param baseDir      the project directory: the SMAP names the sources relative to it
     * @param sourceDir    where the {@code .jasync} files are
     * @param outputDir    where the {@code .java} files are written
     * @param stateFile    where the fingerprint and the list of outputs are kept
     * @param classPath    the class path the sources are checked against
     * @param sourcePath   roots of {@code .java} files that the sources use, which are not compiled yet
     * @param ownClasses   the class output of the project, left out of the fingerprint: it changes whenever the
     *                     project is compiled, and the generated files are an input of that
     */
    record Request(Path baseDir, Path sourceDir, Path outputDir, Path stateFile, List<Path> classPath,
                   List<Path> sourcePath, Path ownClasses, Charset encoding, String pluginVersion) {
    }

    /** {@code regenerated} is false when everything was up to date; {@code diagnostics} are from that run only. */
    record Outcome(boolean regenerated, List<Diagnostic> diagnostics, List<Path> sources) {
        boolean hasErrors() {
            return diagnostics.stream().anyMatch(Diagnostic::isError);
        }
    }

    Outcome run(Request request) throws IOException {
        List<Path> sources = findSources(request.sourceDir());
        String fingerprint = fingerprint(request, sources);
        Properties state = readState(request.stateFile());
        List<String> previousOutputs = outputs(state);

        if (fingerprint.equals(state.getProperty("fingerprint"))
                && previousOutputs.stream().allMatch(o -> Files.isRegularFile(request.outputDir().resolve(o)))) {
            return new Outcome(false, List.of(), sources);
        }

        List<SourceFile> files = new ArrayList<>();
        for (Path source : sources) {
            files.add(new SourceFile(source.toString(), Files.readString(source, request.encoding())));
        }
        List<CompilationResult> results = files.isEmpty() ? List.of() : new JavaAsyncCompiler()
                .compile(files, new CompilerOptions(request.classPath(), request.sourcePath()));

        List<Diagnostic> diagnostics = new ArrayList<>();
        results.forEach(r -> diagnostics.addAll(r.diagnostics()));
        Map<String, Path> byOutput = new HashMap<>();
        for (CompilationResult r : results) {
            Path previous = byOutput.putIfAbsent(r.outputPath(), Path.of(r.source().name()));
            if (previous != null) {
                diagnostics.add(Diagnostic.error(DiagnosticCode.JAVA, r.source().name(), 1, 1,
                        previous + " and " + r.source().name() + " both generate " + r.outputPath()));
            }
        }
        if (diagnostics.stream().anyMatch(Diagnostic::isError)) {
            // The previous outputs stay, so that the build of the Java files is not broken further.
            return new Outcome(true, diagnostics, sources);
        }

        List<String> outputs = new ArrayList<>();
        for (CompilationResult r : results) {
            Path java = request.outputDir().resolve(r.outputPath());
            String projectPath = projectPath(request.baseDir(), Path.of(r.source().name()));
            writeIfChanged(java, r.javaSource().orElseThrow(), request.encoding());
            writeIfChanged(sibling(java, MAP_SUFFIX), r.sourceMap().orElseThrow().toJson(), request.encoding());
            writeIfChanged(sibling(java, SMAP_SUFFIX), r.sourceMap().orElseThrow().toSmap(projectPath),
                    request.encoding());
            outputs.add(r.outputPath());
        }
        for (String old : previousOutputs) {
            if (!outputs.contains(old)) {
                Path java = request.outputDir().resolve(old);
                Files.deleteIfExists(java);
                Files.deleteIfExists(sibling(java, MAP_SUFFIX));
                Files.deleteIfExists(sibling(java, SMAP_SUFFIX));
                prune(java.getParent(), request.outputDir());
            }
        }
        writeState(request.stateFile(), fingerprint, outputs);
        return new Outcome(true, diagnostics, sources);
    }

    static List<Path> findSources(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(SOURCE_EXTENSION)).sorted()
                    .map(Path::toAbsolutePath).toList();
        }
    }

    /** The source as the debugger resolves it: relative to the project, with {@code /}. */
    static String projectPath(Path baseDir, Path source) {
        Path base = baseDir.toAbsolutePath().normalize();
        Path file = source.toAbsolutePath().normalize();
        return (file.startsWith(base) ? base.relativize(file) : file).toString().replace('\\', '/');
    }

    private static Path sibling(Path java, String suffix) {
        return java.resolveSibling(java.getFileName() + suffix);
    }

    private static void writeIfChanged(Path file, String text, Charset encoding) throws IOException {
        byte[] bytes = text.getBytes(encoding);
        if (Files.isRegularFile(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes)) {
            return;
        }
        createFolders(file.getParent());
        Files.write(file, bytes);
    }

    /**
     * VS Code's file watcher on Linux misses folders created in quick succession, and with them every file inside,
     * so the Java extension (which runs this plugin on import) would not see the generated Java. New folders are
     * created one at a time, with a pause after each, as the language server does ({@code GeneratedFiles}).
     */
    private static final long FOLDER_PAUSE_MILLIS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux") ? 250 : 0;

    private static void createFolders(Path dir) throws IOException {
        java.util.ArrayDeque<Path> missing = new java.util.ArrayDeque<>();
        for (Path d = dir.toAbsolutePath(); d != null && !Files.isDirectory(d); d = d.getParent()) {
            missing.push(d);
        }
        for (Path d : missing) {
            Files.createDirectories(d);
            if (FOLDER_PAUSE_MILLIS > 0) {
                try {
                    Thread.sleep(FOLDER_PAUSE_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while creating " + d, e);
                }
            }
        }
    }

    private static void prune(Path dir, Path root) throws IOException {
        Path stop = root.toAbsolutePath().normalize();
        for (Path d = dir; d != null && d.toAbsolutePath().normalize().startsWith(stop)
                && !d.toAbsolutePath().normalize().equals(stop) && Files.isDirectory(d); d = d.getParent()) {
            try (Stream<Path> children = Files.list(d)) {
                if (children.findAny().isPresent()) {
                    return;
                }
            }
            Files.delete(d);
        }
    }

    private static Properties readState(Path file) throws IOException {
        Properties p = new Properties();
        if (Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                p.load(in);
            } catch (IllegalArgumentException e) {
                return new Properties();
            }
        }
        return p;
    }

    private static List<String> outputs(Properties state) {
        List<String> result = new ArrayList<>();
        for (int i = 0; state.getProperty("output." + i) != null; i++) {
            result.add(state.getProperty("output." + i));
        }
        return result;
    }

    private static void writeState(Path file, String fingerprint, List<String> outputs) throws IOException {
        Properties p = new Properties();
        p.setProperty("fingerprint", fingerprint);
        for (int i = 0; i < outputs.size(); i++) {
            p.setProperty("output." + i, outputs.get(i));
        }
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            p.store(out, "JavaAsync generator state");
        }
    }

    /** A hash of everything the generated code depends on. */
    static String fingerprint(Request r, List<Path> sources) throws IOException {
        Map<String, String> inputs = new LinkedHashMap<>();
        inputs.put("plugin", r.pluginVersion());
        inputs.put("encoding", r.encoding().name());
        inputs.put("sourceDir", r.sourceDir().toAbsolutePath().normalize().toString());
        for (Path s : sources) {
            inputs.put("source " + s, stamp(s));
        }
        Path own = r.ownClasses() == null ? null : r.ownClasses().toAbsolutePath().normalize();
        for (Path entry : r.classPath()) {
            Path e = entry.toAbsolutePath().normalize();
            if (e.equals(own)) {
                continue;
            }
            if (Files.isDirectory(e)) {
                for (Path f : walk(e, null)) {
                    inputs.put("class " + f, stamp(f));
                }
            } else {
                inputs.put("classpath " + e, Files.exists(e) ? stamp(e) : "missing");
            }
        }
        for (Path root : r.sourcePath()) {
            for (Path f : walk(root.toAbsolutePath().normalize(), ".java")) {
                inputs.put("java " + f, stamp(f));
            }
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            inputs.forEach((k, v) -> digest.update((k + '\u0000' + v + '\n').getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Path> walk(Path dir, String suffix) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return new ArrayList<>(new TreeSet<>(walk.filter(p -> Files.isRegularFile(p)
                    && (suffix == null || p.toString().endsWith(suffix))).toList()));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static String stamp(Path file) throws IOException {
        return Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis();
    }
}

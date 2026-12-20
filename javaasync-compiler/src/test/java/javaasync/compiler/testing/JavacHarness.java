package javaasync.compiler.testing;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Compiles generated Java sources in memory with the JDK's javac and loads the resulting classes. With the system
 * property {@code javaasync.test.compiler=ecj} the Eclipse compiler (ECJ) is used instead, at the release given by
 * {@code javaasync.test.release} (default: the running JDK's).
 */
public final class JavacHarness {

    private JavacHarness() {
    }

    /**
     * Compiles the sources and returns a class loader for the compiled classes.
     *
     * @param sources generated sources keyed by their output path, e.g. {@code com/acme/Example.java}
     * @throws AssertionError with javac's diagnostics if compilation fails
     */
    public static ClassLoader compile(Map<String, String> sources) {
        if ("ecj".equals(System.getProperty("javaasync.test.compiler"))) {
            return compileWithEcj(sources, System.getProperty("javaasync.test.release"), false);
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) {
            throw new IllegalStateException("No system Java compiler: run the tests on a JDK, not a JRE");
        }
        return compile(sources, javac, List.of("-Xlint:all", "-Werror"));
    }

    /**
     * TODO(eclipse S1): ECJ warns about code that javac accepts silently under {@code -Xlint:all}: the fields of the
     * private {@code $Frame} classes that are written but never read ("The value of the field $Frame.x is not
     * used") and the unused {@code $v} parameter of the generated {@code whenComplete} lambdas. They are warnings
     * only: the code compiles and behaves the same. Remove these patterns when the generator marks the generated
     * members {@code @SuppressWarnings("unused")} or ECJ no longer reports them. Any other problem fails.
     */
    private static final java.util.regex.Pattern KNOWN_ECJ_WARNING = java.util.regex.Pattern.compile(
            "The value of the (field \\$Frame\\.\\S+|lambda parameter \\$v(\\$\\d+)?) is not used");

    /** The problems in ECJ's log other than the known warnings, or an empty string. */
    static String unexpectedEcjProblems(String log) {
        StringBuilder unexpected = new StringBuilder();
        for (String problem : log.split("(?m)^-{10}$")) {
            String text = problem.strip();
            if (text.isEmpty() || text.matches("(?s)\\d+ problems? \\(\\d+ warnings?\\)")) {
                continue;
            }
            String message = text.lines().reduce((first, second) -> second).orElse("");
            boolean known = text.contains("WARNING in") && !text.contains("ERROR in")
                    && KNOWN_ECJ_WARNING.matcher(message).matches();
            if (!known) {
                unexpected.append(text).append("\n----------\n");
            }
        }
        return unexpected.toString();
    }

    /**
     * Compiles with the Eclipse batch compiler (ECJ) from files in a temporary directory. Any error, and any
     * warning that is not in {@link #KNOWN_ECJ_WARNING}, fails the build.
     *
     * @param release the {@code --release} value, or null for the running JDK's
     * @param strictWarnings false to fail on errors only: the behavior tests' scenarios have dead code and unused
     *                       members by design
     */
    public static ClassLoader compileWithEcj(Map<String, String> sources, String release, boolean strictWarnings) {
        try {
            java.nio.file.Path root = java.nio.file.Files.createTempDirectory("javaasync-ecj");
            java.nio.file.Path in = java.nio.file.Files.createDirectory(root.resolve("src"));
            java.nio.file.Path out = java.nio.file.Files.createDirectory(root.resolve("classes"));
            List<String> args = new ArrayList<>(List.of("-proc:none", "-d", out.toString()));
            // ECJ's default is Java 1.8, not the running JDK's
            args.addAll(List.of("--release", release == null || release.isBlank()
                    ? String.valueOf(Runtime.version().feature()) : release));
            for (Map.Entry<String, String> e : sources.entrySet()) {
                java.nio.file.Path file = in.resolve(e.getKey());
                java.nio.file.Files.createDirectories(file.getParent());
                java.nio.file.Files.writeString(file, e.getValue(), java.nio.charset.StandardCharsets.UTF_8);
                args.add(file.toString());
            }
            args.addAll(args.size() - sources.size(), List.of("-encoding", "UTF-8"));
            java.io.StringWriter log = new java.io.StringWriter();
            java.io.PrintWriter writer = new java.io.PrintWriter(log);
            boolean ok = org.eclipse.jdt.internal.compiler.batch.Main.compile(args.toArray(String[]::new), writer,
                    writer, null);
            writer.flush();
            if (!ok || strictWarnings && !unexpectedEcjProblems(log.toString()).isBlank()) {
                throw new AssertionError("ecj failed (release " + release + "):\n" + log);
            }
            Map<String, ByteArrayOutputStream> classes = new HashMap<>();
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(out)) {
                for (java.nio.file.Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                    String name = out.relativize(file).toString().replace('\\', '.').replace('/', '.');
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    bytes.writeBytes(java.nio.file.Files.readAllBytes(file));
                    classes.put(name.substring(0, name.length() - ".class".length()), bytes);
                }
            }
            try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(root)) {
                all.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
            return loaderFor(classes);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static ClassLoader compile(Map<String, String> sources, JavaCompiler javac, List<String> options) {
        List<JavaFileObject> units = new ArrayList<>();
        sources.forEach((path, text) -> units.add(new Source(path, text)));

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Map<String, ByteArrayOutputStream> classes = new HashMap<>();
        StandardJavaFileManager standard = javac.getStandardFileManager(diagnostics, null, null);
        JavaFileManager fileManager = new ForwardingJavaFileManager<>(standard) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind,
                                                       FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("mem:///" + className.replace('.', '/') + kind.extension),
                        kind) {
                    @Override
                    public OutputStream openOutputStream() {
                        return classes.computeIfAbsent(className, k -> new ByteArrayOutputStream());
                    }
                };
            }
        };

        boolean ok = javac.getTask(null, fileManager, diagnostics, options, null, units).call();
        boolean warned = diagnostics.getDiagnostics().stream().anyMatch(d ->
                d.getKind() == javax.tools.Diagnostic.Kind.WARNING
                        || d.getKind() == javax.tools.Diagnostic.Kind.MANDATORY_WARNING);
        if (!ok || warned) {
            StringBuilder sb = new StringBuilder("compilation failed:");
            diagnostics.getDiagnostics().forEach(d -> sb.append('\n').append(d));
            throw new AssertionError(sb.toString());
        }
        return loaderFor(classes);
    }

    private static ClassLoader loaderFor(Map<String, ByteArrayOutputStream> classes) {
        return new ClassLoader(JavacHarness.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                ByteArrayOutputStream bytes = classes.get(name);
                if (bytes == null) {
                    throw new ClassNotFoundException(name);
                }
                byte[] b = bytes.toByteArray();
                return defineClass(name, b, 0, b.length);
            }
        };
    }

    private static final class Source extends SimpleJavaFileObject {
        private final String text;

        Source(String path, String text) {
            super(URI.create("string:///" + path), Kind.SOURCE);
            this.text = text;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return text;
        }
    }
}

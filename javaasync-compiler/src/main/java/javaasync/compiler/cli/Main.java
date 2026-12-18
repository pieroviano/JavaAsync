package javaasync.compiler.cli;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javaasync.compiler.CompilationResult;
import javaasync.compiler.CompilerOptions;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.JavaAsyncCompiler;
import javaasync.compiler.SourceFile;

/**
 * Command-line entry point.
 *
 * <pre>javaasync -d &lt;output-dir&gt; [-cp &lt;path&gt;] [-encoding &lt;charset&gt;] [--source-map] [--diagnostics=json]
 * &lt;file-or-directory&gt;...</pre>
 *
 * Directories are searched recursively for {@code *.jasync} files. Each output file is written to
 * {@code <output-dir>/<package path>/<name>.java}. Nothing is written if any input has errors.
 */
public final class Main {

    public static final int EXIT_OK = 0;
    public static final int EXIT_COMPILE_ERRORS = 1;
    public static final int EXIT_USAGE = 2;
    public static final int EXIT_IO_ERROR = 3;
    /** A bug in JavaAsync itself, not in the input. */
    public static final int EXIT_INTERNAL_ERROR = 4;

    static final String SOURCE_EXTENSION = ".jasync";

    private static final String USAGE = """
            Usage: javaasync -d <output-dir> [-cp <path>] [-sourcepath <path>] [-encoding <charset>]
                            [--source-map]
                            [--diagnostics=json] <file-or-directory>...

            Translates JavaAsync sources to standard Java sources.
            Directories are searched recursively for *%s files.

            Options:
              -d <dir>     Directory for the generated .java files (required).
              -cp <path>, -classpath <path>, --class-path <path>
                           Classes and jars the sources use, separated by '%s'.
              -sourcepath <path>, --source-path <path>
                           Roots of .java sources the sources use, for types that are not compiled yet.
              -encoding <charset>
                           Encoding of the sources (default UTF-8); output is written in the same encoding.
              --source-map  Also write <name>.java.jasyncmap next to each generated file: a JSON map from the
                           generated lines to the lines of the source.
              --diagnostics=json
                           Print the diagnostics as one JSON document on standard output instead of text on
                           standard error. --diagnostics=text is the default.
              --version    Show the version.
              -h, --help   Show this help.

            Exit codes: 0 success, 1 errors in the sources, 2 usage error, 3 I/O error, 4 internal error.
            """.formatted(SOURCE_EXTENSION, File.pathSeparator);

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** Runs the tool and returns the process exit code. */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Path outputDir = null;
        List<Path> classPath = new ArrayList<>();
        List<Path> sourcePath = new ArrayList<>();
        List<Path> inputs = new ArrayList<>();
        Charset encoding = StandardCharsets.UTF_8;
        boolean sourceMaps = false;
        boolean jsonDiagnostics = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> {
                    out.print(USAGE);
                    return EXIT_OK;
                }
                case "--version", "-version" -> {
                    out.println("javaasync " + version());
                    return EXIT_OK;
                }
                case "-encoding", "--encoding" -> {
                    if (++i == args.length) {
                        return usageError(err, "missing charset after " + arg);
                    }
                    try {
                        encoding = Charset.forName(args[i]);
                    } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
                        return usageError(err, "unsupported encoding " + args[i]);
                    }
                }
                case "--source-map" -> sourceMaps = true;
                case "--diagnostics=json" -> jsonDiagnostics = true;
                case "--diagnostics=text" -> jsonDiagnostics = false;
                case "-d" -> {
                    if (++i == args.length) {
                        return usageError(err, "missing directory after -d");
                    }
                    outputDir = Paths.get(args[i]);
                }
                case "-cp", "-classpath", "--class-path" -> {
                    if (++i == args.length) {
                        return usageError(err, "missing path after " + arg);
                    }
                    for (String entry : args[i].split(File.pathSeparator)) {
                        if (!entry.isEmpty()) {
                            classPath.add(Paths.get(entry));
                        }
                    }
                }
                case "-sourcepath", "--source-path" -> {
                    if (++i == args.length) {
                        return usageError(err, "missing path after " + arg);
                    }
                    for (String entry : args[i].split(File.pathSeparator)) {
                        if (!entry.isEmpty()) {
                            sourcePath.add(Paths.get(entry));
                        }
                    }
                }
                default -> {
                    if (arg.startsWith("-")) {
                        return usageError(err, "unknown option " + arg);
                    }
                    inputs.add(Paths.get(arg));
                }
            }
        }
        if (outputDir == null) {
            return usageError(err, "an output directory is required (-d <dir>)");
        }
        if (inputs.isEmpty()) {
            return usageError(err, "no input files");
        }

        try {
            List<Path> files = collectSources(inputs, err);
            if (files == null) {
                return EXIT_USAGE;
            }
            if (files.isEmpty()) {
                return usageError(err, "no " + SOURCE_EXTENSION + " files found");
            }
            return compile(files, outputDir, new CompilerOptions(classPath, sourcePath), encoding, sourceMaps, jsonDiagnostics,
                    out, err);
        } catch (IOException | UncheckedIOException e) {
            err.println("javaasync: error: " + e.getMessage());
            return EXIT_IO_ERROR;
        } catch (RuntimeException | StackOverflowError e) {
            err.println("javaasync: internal error: " + e + "; please report it with the input that caused it");
            e.printStackTrace(err);
            return EXIT_INTERNAL_ERROR;
        }
    }

    /** The version from the jar manifest, or "development build" when run from classes. */
    static String version() {
        String v = Main.class.getPackage().getImplementationVersion();
        return v != null ? v : "development build";
    }

    private static int compile(List<Path> files, Path outputDir, CompilerOptions options, Charset encoding,
                               boolean sourceMaps, boolean jsonDiagnostics, PrintStream out,
                               PrintStream err) throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        Map<String, String> texts = new HashMap<>();
        for (Path file : files) {
            String text = Files.readString(file, encoding);
            sources.add(new SourceFile(file.toString(), text));
            texts.put(file.toString(), text);
        }
        List<CompilationResult> results = new JavaAsyncCompiler().compile(sources, options);
        int errors = 0;
        List<String> json = new ArrayList<>();
        for (CompilationResult result : results) {
            for (Diagnostic d : result.diagnostics()) {
                if (jsonDiagnostics) {
                    json.add(d.toJson());
                } else {
                    err.println(d);
                    printExcerpt(err, texts.get(d.source()), d);
                }
                if (d.isError()) {
                    errors++;
                }
            }
        }
        Map<String, Path> outputs = new HashMap<>();
        for (CompilationResult r : results) {
            Path previous = outputs.putIfAbsent(r.outputPath(), Paths.get(r.source().name()));
            if (previous != null) {
                String message = previous + " and " + r.source().name() + " both generate " + r.outputPath();
                if (jsonDiagnostics) {
                    json.add(Diagnostic.error(DiagnosticCode.JAVA, r.source().name(), 1, 1, message).toJson());
                } else {
                    err.println("javaasync: error: " + message);
                }
                errors++;
            }
        }
        if (jsonDiagnostics) {
            out.println("{\"diagnostics\":[" + String.join(",", json) + "]}");
        }
        if (errors > 0) {
            if (!jsonDiagnostics) {
                err.println(errors + (errors == 1 ? " error" : " errors"));
            }
            return EXIT_COMPILE_ERRORS;
        }

        for (CompilationResult r : results) {
            Path target = outputDir.resolve(r.outputPath());
            Files.createDirectories(target.getParent());
            Files.writeString(target, r.javaSource().orElseThrow(), encoding);
            if (sourceMaps) {
                Files.writeString(target.resolveSibling(target.getFileName() + ".jasyncmap"),
                        r.sourceMap().orElseThrow().toJson(), encoding);
            }
        }
        return EXIT_OK;
    }

    /** The source line of the diagnostic and a caret under its column, as javac prints them. */
    static void printExcerpt(PrintStream err, String text, Diagnostic d) {
        if (text == null || d.line() < 1) {
            return;
        }
        String[] lines = text.split("\\r\\n|\\r|\\n", -1);
        if (d.line() > lines.length) {
            return;
        }
        String line = lines[d.line() - 1];
        StringBuilder caret = new StringBuilder();
        for (int i = 0; i < Math.min(d.column() - 1, line.length()); i++) {
            caret.append(line.charAt(i) == '\t' ? '\t' : ' ');
        }
        err.println(line);
        err.println(caret.append('^'));
    }

    /** Explicit files are taken as given; directories are searched for source files. Null on a usage error. */
    private static List<Path> collectSources(List<Path> inputs, PrintStream err) throws IOException {
        Set<Path> files = new LinkedHashSet<>();
        for (Path input : inputs) {
            if (Files.isDirectory(input)) {
                try (Stream<Path> walk = Files.walk(input)) {
                    walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(SOURCE_EXTENSION))
                            .sorted()
                            .forEach(files::add);
                }
            } else if (Files.isRegularFile(input)) {
                files.add(input);
            } else {
                usageError(err, "file not found: " + input);
                return null;
            }
        }
        return new ArrayList<>(files);
    }

    private static int usageError(PrintStream err, String message) {
        err.println("javaasync: error: " + message);
        err.println("Run 'javaasync --help' for usage.");
        return EXIT_USAGE;
    }
}

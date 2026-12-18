package javaasync.compiler.cli;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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
import javaasync.compiler.JavaAsyncCompiler;
import javaasync.compiler.SourceFile;

/**
 * Command-line entry point.
 *
 * <pre>javaasync -d &lt;output-dir&gt; &lt;file-or-directory&gt;...</pre>
 *
 * Directories are searched recursively for {@code *.jasync} files. Each output file is written to
 * {@code <output-dir>/<package path>/<name>.java}. Nothing is written if any input has errors.
 */
public final class Main {

    public static final int EXIT_OK = 0;
    public static final int EXIT_COMPILE_ERRORS = 1;
    public static final int EXIT_USAGE = 2;
    public static final int EXIT_IO_ERROR = 3;

    static final String SOURCE_EXTENSION = ".jasync";

    private static final String USAGE = """
            Usage: javaasync -d <output-dir> [-cp <path>] <file-or-directory>...

            Translates JavaAsync sources to standard Java sources.
            Directories are searched recursively for *%s files.

            Options:
              -d <dir>     Directory for the generated .java files (required).
              -cp <path>, -classpath <path>, --class-path <path>
                           Classes and jars the sources use, separated by '%s'.
              -h, --help   Show this help.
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
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> {
                    out.print(USAGE);
                    return EXIT_OK;
                }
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
            return compile(files, outputDir, new CompilerOptions(classPath), err);
        } catch (IOException | UncheckedIOException e) {
            err.println("javaasync: error: " + e.getMessage());
            return EXIT_IO_ERROR;
        }
    }

    private static int compile(List<Path> files, Path outputDir, CompilerOptions options, PrintStream err)
            throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        for (Path file : files) {
            sources.add(new SourceFile(file.toString(), Files.readString(file, StandardCharsets.UTF_8)));
        }
        List<CompilationResult> results = new JavaAsyncCompiler().compile(sources, options);
        int errors = 0;
        for (CompilationResult result : results) {
            for (Diagnostic d : result.diagnostics()) {
                err.println(d);
                if (d.isError()) {
                    errors++;
                }
            }
        }

        Map<String, Path> outputs = new HashMap<>();
        for (CompilationResult r : results) {
            Path previous = outputs.putIfAbsent(r.outputPath(), Paths.get(r.source().name()));
            if (previous != null) {
                err.println("javaasync: error: " + previous + " and " + r.source().name()
                        + " both generate " + r.outputPath());
                errors++;
            }
        }
        if (errors > 0) {
            err.println(errors + (errors == 1 ? " error" : " errors"));
            return EXIT_COMPILE_ERRORS;
        }

        for (CompilationResult r : results) {
            Path target = outputDir.resolve(r.outputPath());
            Files.createDirectories(target.getParent());
            Files.writeString(target, r.javaSource().orElseThrow(), StandardCharsets.UTF_8);
        }
        return EXIT_OK;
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

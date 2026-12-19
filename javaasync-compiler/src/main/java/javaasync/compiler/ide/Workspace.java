package javaasync.compiler.ide;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import javaasync.compiler.CompilationResult;
import javaasync.compiler.CompilerOptions;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.JavaAsyncCompiler;
import javaasync.compiler.SourceFile;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.compiler.semantic.EditorSession;
import javaasync.compiler.semantic.JavacAttribution;
import javax.tools.StandardJavaFileManager;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ErrorNode;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * The compiler for an editor: the documents that are open, the {@code .jasync} files on disk, and the class path
 * that they are analyzed against.
 *
 * <ul>
 *   <li>{@link #analyze} answers while the user types: problems, also for incomplete code, and questions about
 *       positions. It reads the desugared view of all documents (so that they can refer to each other) and does
 *       not run the state-machine transformation.</li>
 *   <li>{@link #generate} produces the Java file and its source map, as the command line does.</li>
 * </ul>
 *
 * <p>Documents are identified by URI. A {@code file:} URI is normalized, so that {@code file:///c%3A/x} and
 * {@code file:///C:/x} are the same document. An open document replaces the file on disk with the same URI.
 *
 * <p>A workspace keeps one javac file manager, which is what makes repeated analysis fast (the class path is
 * indexed once). Its methods are synchronized: calls are serialized, and slow ones block the others. Needs a JDK
 * ({@code jdk.compiler}) at run time. Close it when done.
 */
public final class Workspace implements AutoCloseable {

    private static final String EXTENSION = ".jasync";

    /** A document parsed and checked, for as long as its text does not change. */
    private record Prepared(String text, ParsedUnit parsed, List<Diagnostic> diagnostics, List<AsyncMethod> methods,
                            Set<AsyncMethod> blanked, Throwable failure, List<Range> bodies) {
    }

    private record DiskFile(long modified, long size, String text) {
    }

    private final Object lock = new Object();
    private final Map<String, String> open = new TreeMap<>();
    private final Map<Path, DiskFile> disk = new HashMap<>();
    private final Map<String, Prepared> prepared = new HashMap<>();
    private List<Path> classPath = List.of();
    private List<Path> sourcePath = List.of();
    private StandardJavaFileManager fileManager;

    /** The class path to analyze against: compiled classes and jars. Resets the index of the class path. */
    public void setClassPath(List<Path> classPath) {
        synchronized (lock) {
            List<Path> copy = classPath.stream().filter(Workspace::readable).toList();
            if (!copy.equals(this.classPath)) {
                this.classPath = copy;
                closeFileManager();
            }
        }
    }

    /** False for an archive that cannot be opened: javac fails on the whole class path because of it. */
    private static boolean readable(Path entry) {
        if (!Files.isRegularFile(entry)) {
            return true;
        }
        try (java.util.zip.ZipFile ignored = new java.util.zip.ZipFile(entry.toFile())) {
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The source roots: directories searched for {@code .jasync} files, which the documents may refer to. */
    public void setSourcePath(List<Path> sourcePath) {
        synchronized (lock) {
            this.sourcePath = List.copyOf(sourcePath);
        }
    }

    /** Opens a document, or replaces the text of an open one. */
    public void setDocument(String uri, String text) {
        synchronized (lock) {
            open.put(normalize(uri), text);
        }
    }

    /** Closes a document: from now on the file on disk, if any, counts. */
    public void closeDocument(String uri) {
        synchronized (lock) {
            open.remove(normalize(uri));
        }
    }

    /** The URIs of all documents: open ones, and {@code .jasync} files in the source roots. */
    public List<String> documents() {
        synchronized (lock) {
            return List.copyOf(allTexts().keySet());
        }
    }

    /**
     * Analyzes a document. Never throws on the contents of the documents, however incomplete.
     *
     * @throws IllegalArgumentException if the workspace has no such document
     */
    public Analysis analyze(String uri) {
        return analyze(uri, -1);
    }

    /**
     * Like {@link #analyze(String)} for the declarations of all documents and the code of one position only: the
     * bodies of the methods that do not contain {@code focus} are not analyzed. Faster; for questions that the
     * rest of the code cannot change (completion, signatures). Problems of the stubbed code are missing.
     */
    private Analysis analyzeFocused(String uri, int focus) {
        return analyze(uri, focus);
    }

    private Analysis analyze(String uri, int focus) {
        synchronized (lock) {
            String key = normalize(uri);
            Map<String, String> texts = allTexts();
            if (!texts.containsKey(key)) {
                throw new IllegalArgumentException("No such document: " + uri);
            }
            Map<String, Prepared> all = new LinkedHashMap<>();
            texts.forEach((u, text) -> all.put(u, prepare(u, text)));
            Prepared target = all.get(key);

            List<EditorSession.Unit> units = new ArrayList<>();
            EditorSession.Unit targetUnit = null;
            for (Map.Entry<String, Prepared> e : all.entrySet()) {
                Prepared p = e.getValue();
                if (p.failure() != null) {
                    continue; // cannot be desugared
                }
                EditorSession.Unit unit = new EditorSession.Unit(e.getKey(), p.parsed(), outputPath(p.parsed()),
                        p.methods(), focus < 0 ? p.blanked() : blankedExcept(p, e.getKey().equals(key) ? focus : -1),
                        focus < 0 ? List.of() : stubs(p, e.getKey().equals(key) ? focus : -1));
                units.add(unit);
                if (e.getKey().equals(key)) {
                    targetUnit = unit;
                }
            }

            List<Problem> problems = new ArrayList<>();
            for (Diagnostic d : target.diagnostics()) {
                problems.add(new Problem(d, rangeOf(target, d)));
            }
            EditorSession session = null;
            Throwable failure = target.failure();
            if (targetUnit != null) {
                session = EditorSession.analyze(units, fileManager());
                if (session.failure().isPresent()) {
                    failure = session.failure().get();
                    // javac can fail on the trees of incomplete code: try again with the documents that parse.
                    List<EditorSession.Unit> clean = units.stream()
                            .filter(u -> u.parsed().syntaxErrors().isEmpty()).toList();
                    if (clean.size() < units.size()) {
                        EditorSession retry = EditorSession.analyze(clean, fileManager());
                        if (retry.failure().isEmpty() && clean.contains(targetUnit)) {
                            session = retry;
                            failure = null;
                        }
                    }
                }
                problems.addAll(session.problems(targetUnit));
            }
            problems.sort(Comparator.comparingInt((Problem p) -> p.range().start())
                    .thenComparingInt(p -> p.range().end()));
            return new Analysis(lock, key, target.text(), problems, session, targetUnit, failure);
        }
    }

    /**
     * What can be typed at {@code offset}: scope names, or members after a dot. The document is analyzed with the
     * word at the cursor replaced by a name, so that incomplete code such as {@code list.} parses. Empty if the
     * position cannot be analyzed, e.g. because the method around it has other syntax errors.
     *
     * @throws IllegalArgumentException if the workspace has no such document
     */
    public Optional<Completions> complete(String uri, int offset) {
        synchronized (lock) {
            String key = normalize(uri);
            String text = requireText(key, uri);
            int cursor = Math.max(0, Math.min(offset, text.length()));
            int start = cursor;
            while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) {
                start--;
            }
            int end = cursor;
            while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
                end++;
            }
            Range word = new Range(start, end);
            String prefix = text.substring(start, cursor);
            String head = text.substring(0, start) + EditorSession.CURSOR;
            // Other forms for a dot at the end of a statement that is not finished or not a statement by itself.
            String rest = text.substring(end);
            int next = 0;
            while (next < rest.length() && (rest.charAt(next) == ' ' || rest.charAt(next) == '\t')) {
                next++;
            }
            boolean endOfStatement = next >= rest.length() || "\r\n}".indexOf(rest.charAt(next)) >= 0;
            String[] tails = endOfStatement ? new String[] {";" + rest, "();" + rest, rest, "()" + rest}
                    : new String[] {rest, "()" + rest, ";" + rest, "();" + rest};
            for (String tail : tails) {
                Optional<Completions> result = analyzeWith(key, head + tail, start).completionsAt(start, word, prefix);
                if (result.isPresent()) {
                    return result;
                }
            }
            return Optional.empty();
        }
    }

    /**
     * The signatures of the method or constructor that the call around {@code offset} refers to, and the argument
     * at the position. Works in incomplete calls such as {@code f(a, }.
     *
     * @throws IllegalArgumentException if the workspace has no such document
     */
    public Optional<Signatures> signatureHelp(String uri, int offset) {
        synchronized (lock) {
            String key = normalize(uri);
            String text = requireText(key, uri);
            int cursor = Math.max(0, Math.min(offset, text.length()));
            Optional<Signatures> result = analyzeWith(key, text, cursor).signatureAt(cursor);
            if (result.isPresent()) {
                return result;
            }
            // An empty argument, or an unclosed call: put an argument (and the parenthesis) at the cursor, and end
            // the statement if needed.
            String rest = text.substring(cursor);
            for (String patch : new String[] {EditorSession.CURSOR + rest, EditorSession.CURSOR + ")" + rest,
                    EditorSession.CURSOR + ");" + rest}) {
                result = analyzeWith(key, text.substring(0, cursor) + patch, cursor).signatureAt(cursor);
                if (result.isPresent()) {
                    return result;
                }
            }
            return Optional.empty();
        }
    }

    private String requireText(String key, String uri) {
        String text = allTexts().get(key);
        if (text == null) {
            throw new IllegalArgumentException("No such document: " + uri);
        }
        return text;
    }

    /** Analyzes a document as if it had this text, without changing the workspace. */
    private Analysis analyzeWith(String key, String text, int focus) {
        String previous = open.get(key);
        Prepared preparedBefore = prepared.get(key);
        open.put(key, text);
        try {
            return analyzeFocused(key, focus);
        } finally {
            if (previous == null) {
                open.remove(key);
            } else {
                open.put(key, previous);
            }
            if (preparedBefore == null) {
                prepared.remove(key);
            } else {
                prepared.put(key, preparedBefore);
            }
        }
    }

    /**
     * Generates the Java file for a document, with all documents available to resolve what it refers to.
     * The result has no Java text if the document has errors, or if it needs a document that has errors. Never
     * throws on the contents of the documents; a failure of the compiler itself is reported as a diagnostic.
     *
     * @throws IllegalArgumentException if the workspace has no such document
     */
    public Generated generate(String uri) {
        synchronized (lock) {
            String key = normalize(uri);
            Map<String, String> texts = allTexts();
            if (!texts.containsKey(key)) {
                throw new IllegalArgumentException("No such document: " + uri);
            }
            try {
                Map<String, CompilationResult> results = compile(texts);
                CompilationResult mine = results.get(key);
                if (mine.javaSource().isEmpty() && !mine.hasErrors()) {
                    // Blocked by errors in other documents: generate without them, if this one can do without.
                    Map<String, String> others = new LinkedHashMap<>(texts);
                    results.forEach((u, r) -> {
                        if (!u.equals(key) && r.hasErrors()) {
                            others.remove(u);
                        }
                    });
                    mine = compile(others).get(key);
                }
                return new Generated(key, mine.outputPath(), mine.javaSource(), mine.sourceMap(),
                        mine.diagnostics());
            } catch (RuntimeException | StackOverflowError e) {
                Diagnostic d = Diagnostic.error(DiagnosticCode.INTERNAL, key, 1, 1,
                        "internal error: " + e + "; please report it with the input that caused it");
                return new Generated(key, "", Optional.empty(), Optional.empty(), List.of(d));
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            closeFileManager();
            open.clear();
            disk.clear();
            prepared.clear();
        }
    }

    // ---------------------------------------------------------------------------------------------------------

    private Map<String, CompilationResult> compile(Map<String, String> texts) {
        List<SourceFile> sources = new ArrayList<>();
        texts.forEach((u, text) -> sources.add(new SourceFile(u, text)));
        List<CompilationResult> results = new JavaAsyncCompiler().compile(sources, new CompilerOptions(classPath),
                fileManager());
        Map<String, CompilationResult> byUri = new LinkedHashMap<>();
        for (CompilationResult r : results) {
            byUri.put(r.source().name(), r);
        }
        return byUri;
    }

    private StandardJavaFileManager fileManager() {
        if (fileManager == null) {
            try {
                fileManager = JavacAttribution.newFileManager(classPath);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return fileManager;
    }

    private void closeFileManager() {
        if (fileManager != null) {
            try {
                fileManager.close();
            } catch (IOException e) {
                // Nothing to do: it is replaced anyway.
            }
            fileManager = null;
        }
    }

    /** The text of all documents by normalized URI, in URI order. Open documents win over files. */
    private Map<String, String> allTexts() {
        Map<String, String> texts = new TreeMap<>();
        Set<Path> seen = new HashSet<>();
        for (Path root : sourcePath) {
            Path absolute = root.toAbsolutePath().normalize();
            if (!Files.isDirectory(absolute)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(absolute)) {
                for (Path file : (Iterable<Path>) walk.filter(p -> p.toString().endsWith(EXTENSION)
                        && Files.isRegularFile(p))::iterator) {
                    seen.add(file);
                    String text = read(file);
                    if (text != null) {
                        texts.put(normalize(file.toUri().toString()), text);
                    }
                }
            } catch (IOException | UncheckedIOException e) {
                // A directory that cannot be read has no documents.
            }
        }
        disk.keySet().retainAll(seen);
        texts.putAll(open);
        prepared.keySet().retainAll(texts.keySet());
        return texts;
    }

    /** The text of the file, read again only if it changed; null if it cannot be read. */
    private String read(Path file) {
        try {
            long modified = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            DiskFile cached = disk.get(file);
            if (cached != null && cached.modified() == modified && cached.size() == size) {
                return cached.text();
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            disk.put(file, new DiskFile(modified, size, text));
            return text;
        } catch (IOException e) {
            return null;
        }
    }

    static String normalize(String uri) {
        try {
            URI parsed = new URI(uri);
            if ("file".equalsIgnoreCase(parsed.getScheme())) {
                String key = Paths.get(parsed).toUri().toString();
                // The drive letter has no case: VS Code sends "c%3A", Java paths say "C:".
                if (key.matches("(?s)file:///[A-Za-z]:.*")) {
                    key = key.substring(0, 8) + Character.toUpperCase(key.charAt(8)) + key.substring(9);
                }
                return key;
            }
        } catch (java.net.URISyntaxException | RuntimeException e) {
            // Not a URI we know: it is only a name.
        }
        return uri;
    }

    private static String outputPath(ParsedUnit unit) {
        String fileName = unit.source().baseName() + ".java";
        var pkg = unit.tree().packageDeclaration();
        return pkg == null || pkg.qualifiedName() == null ? fileName
                : pkg.qualifiedName().getText().replace('.', '/') + "/" + fileName;
    }

    /** Parses and validates; the result is kept while the text stays the same. */
    private Prepared prepare(String uri, String text) {
        Prepared cached = prepared.get(uri);
        if (cached != null && cached.text().equals(text)) {
            return cached;
        }
        Prepared p = doPrepare(uri, text);
        prepared.put(uri, p);
        return p;
    }

    private Prepared doPrepare(String uri, String text) {
        ParsedUnit unit = ParsedUnit.parse(new SourceFile(uri, text));
        List<Diagnostic> diagnostics = new ArrayList<>(unit.syntaxErrors());
        List<AsyncMethod> methods = new ArrayList<>();
        Set<AsyncMethod> blanked = new HashSet<>();
        try {
            AsyncValidator.Result validation = AsyncValidator.validate(unit);
            diagnostics.addAll(validation.diagnostics());
            List<AsyncMethod> found = validation.methods();
            diagnostics.addAll(AsyncValidator.nestedAsyncDiagnostics(unit, found));

            List<Integer> errorOffsets = new ArrayList<>();
            for (Diagnostic d : diagnostics) {
                if (d.isError()) {
                    errorOffsets.add(offsetOf(text, d));
                }
            }
            for (AsyncMethod m : found) {
                if (AsyncValidator.isNestedInAnotherAsyncMethod(m, found)) {
                    continue; // inside another one: that one is blanked, with all it contains
                }
                int start = m.declaration().getStart().getStartIndex();
                int stop = m.declaration().getStop() == null ? text.length()
                        : m.declaration().getStop().getStopIndex() + 1;
                boolean broken = hasParseError(m.declaration()) || !m.hasBody()
                        || m.body().getStart() == null || m.body().getStop() == null
                        || m.declaration().getStop() == null
                        || errorOffsets.stream().anyMatch(o -> start <= o && o <= stop)
                        || found.stream().anyMatch(n -> n != m && AsyncValidator.isNestedInAnotherAsyncMethod(n,
                                List.of(m, n)));
                methods.add(m);
                if (broken) {
                    blanked.add(m);
                }
            }
            for (AsyncMethod m : methods) {
                // An async lambda in a body that is replaced by a stub is part of that stub.
                for (AsyncMethod b = AsyncValidator.enclosingBody(m, found); b != null;
                     b = AsyncValidator.enclosingBody(b, found)) {
                    if (blanked.contains(b)) {
                        blanked.add(m);
                    }
                }
            }
            return new Prepared(text, unit, diagnostics, methods, blanked, null, bodiesOf(unit, found));
        } catch (RuntimeException | StackOverflowError e) {
            // The tree of incomplete code was not what the validator expects: only the syntax errors remain.
            return new Prepared(text, unit, new ArrayList<>(unit.syntaxErrors()), List.of(), Set.of(), e, List.of());
        }
    }

    /** The bodies of all methods and constructors, as ranges of the text (end exclusive). */
    private static List<Range> bodiesOf(ParsedUnit unit, List<AsyncMethod> asyncMethods) {
        List<Range> bodies = new ArrayList<>();
        new org.antlr.v4.runtime.tree.ParseTreeWalker().walk(new javaasync.grammar.JavaAsyncParserBaseListener() {
            @Override
            public void enterMethodDeclaration(javaasync.grammar.JavaAsyncParser.MethodDeclarationContext ctx) {
                if (ctx.methodBody() != null) {
                    add(ctx.methodBody().block());
                }
            }

            @Override
            public void enterConstructorDeclaration(javaasync.grammar.JavaAsyncParser.ConstructorDeclarationContext ctx) {
                add(ctx.constructorBody);
            }

            @Override
            public void enterInterfaceCommonBodyDeclaration(
                    javaasync.grammar.JavaAsyncParser.InterfaceCommonBodyDeclarationContext ctx) {
                if (ctx.methodBody() != null) {
                    add(ctx.methodBody().block());
                }
            }

            private void add(org.antlr.v4.runtime.ParserRuleContext block) {
                if (block != null && block.getStart() != null && block.getStop() != null
                        && block.exception == null && block.getStop().getStopIndex() >= block.getStart().getStartIndex()) {
                    bodies.add(new Range(block.getStart().getStartIndex(), block.getStop().getStopIndex() + 1));
                }
            }
        }, unit.tree());
        return bodies;
    }

    /** The async methods that stand in for their body, for a focused analysis: all but the one that contains {@code focus}. */
    private static Set<AsyncMethod> blankedExcept(Prepared p, int focus) {
        Set<AsyncMethod> blanked = new HashSet<>(p.blanked());
        for (AsyncMethod m : p.methods()) {
            Range body = !m.hasBody() || m.body().getStart() == null
                    || m.body().getStop() == null ? null
                    : new Range(m.body().getStart().getStartIndex(), m.body().getStop().getStopIndex() + 1);
            if (body == null || !(focus >= body.start() && focus <= body.end())) {
                blanked.add(m);
            }
        }
        return blanked;
    }

    /** Bodies to stub: all but the one that contains {@code focus}, and those that async methods are part of. */
    private static List<Range> stubs(Prepared p, int focus) {
        List<Range> stubs = new ArrayList<>();
        bodies:
        for (Range body : p.bodies()) {
            if (focus >= body.start() && focus <= body.end()) {
                continue;
            }
            for (AsyncMethod m : p.methods()) {
                int start = m.declaration().getStart().getStartIndex();
                int end = m.declaration().getStop() == null ? Integer.MAX_VALUE
                        : m.declaration().getStop().getStopIndex() + 1;
                if (start < body.end() && body.start() < end) {
                    continue bodies; // inside an async method or around one: left alone
                }
            }
            if (stubs.stream().noneMatch(s -> s.start() <= body.start() && body.end() <= s.end())) {
                stubs.removeIf(s -> body.start() <= s.start() && s.end() <= body.end());
                stubs.add(body);
            }
        }
        return stubs;
    }

    private static boolean hasParseError(ParseTree tree) {
        if (tree instanceof ErrorNode
                || tree instanceof org.antlr.v4.runtime.ParserRuleContext c && c.exception != null) {
            return true;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (hasParseError(tree.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /** The offset of the line and column of a diagnostic. */
    private static int offsetOf(String text, Diagnostic d) {
        int offset = 0;
        for (int line = 1; line < d.line() && offset < text.length(); offset++) {
            if (text.charAt(offset) == '\n') {
                line++;
            }
        }
        return Math.min(offset + Math.max(d.column() - 1, 0), text.length());
    }

    /** The token at the position of the diagnostic, or one character. */
    private static Range rangeOf(Prepared p, Diagnostic d) {
        String text = p.text();
        int offset = offsetOf(text, d);
        for (Token t : p.parsed().tokens().getTokens()) {
            if (t.getStartIndex() <= offset && offset <= t.getStopIndex() && t.getType() != Token.EOF) {
                return new Range(t.getStartIndex(), Math.min(t.getStopIndex() + 1, text.length()));
            }
        }
        return new Range(offset, Math.min(offset + 1, text.length()));
    }
}

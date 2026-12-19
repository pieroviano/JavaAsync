package javaasync.compiler.semantic;

import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Scope;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TryTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.analysis.AsyncValidator;
import javaasync.compiler.parse.ParsedUnit;
import org.antlr.v4.runtime.Token;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.IntersectionType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.UnionType;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Types;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * Attributes the desugared view of all input files together with javac (language spec, section 10), and
 * reports javac's errors at their positions in the original sources.
 */
public final class JavacAttribution {

    /** One input file. */
    public record Unit(ParsedUnit parsed, String outputPath, List<AsyncMethod> methods) {
    }

    /** One semantic model per unit, in input order; empty if there are errors. */
    public record Result(List<SemanticModel> models, List<Diagnostic> errors) {
    }

    private static final Set<ElementKind> LOCALS = Set.of(ElementKind.PARAMETER, ElementKind.LOCAL_VARIABLE,
            ElementKind.EXCEPTION_PARAMETER, ElementKind.RESOURCE_VARIABLE, ElementKind.BINDING_VARIABLE);

    private JavacAttribution() {
    }

    public static Result attribute(List<Unit> units, List<Path> classPath) {
        return attribute(units, classPath, List.of());
    }

    /** Like {@link #attribute(List, List)}; types missing from the class path are also looked up in the source path. */
    public static Result attribute(List<Unit> units, List<Path> classPath, List<Path> sourcePath) {
        JavaCompiler javac = systemCompiler();
        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = newFileManager(javac, classPath, collector)) {
            if (!sourcePath.isEmpty()) {
                files.setLocationFromPaths(StandardLocation.SOURCE_PATH, sourcePath);
            }
            return attribute(units, files, collector);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Like {@link #attribute(List, List)} with a file manager that the caller owns and keeps: reusing one saves the
     * time javac needs to index the class path. Its class path is set by the owner, see {@link #newFileManager}.
     * Not thread-safe.
     */
    public static Result attribute(List<Unit> units, StandardJavaFileManager files) {
        return attribute(units, files, new DiagnosticCollector<>());
    }

    /** A file manager for the class path; the caller closes it. */
    public static StandardJavaFileManager newFileManager(List<Path> classPath) throws IOException {
        return newFileManager(systemCompiler(), classPath, new DiagnosticCollector<>());
    }

    static JavaCompiler systemCompiler() {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) {
            throw new IllegalStateException("JavaAsync needs the Java compiler: run it on a JDK, not a JRE");
        }
        return javac;
    }

    private static StandardJavaFileManager newFileManager(JavaCompiler javac, List<Path> classPath,
                                                          DiagnosticCollector<JavaFileObject> collector)
            throws IOException {
        StandardJavaFileManager files = javac.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8);
        files.setLocationFromPaths(StandardLocation.CLASS_PATH, classPath);
        return files;
    }

    private static Result attribute(List<Unit> units, StandardJavaFileManager files,
                                    DiagnosticCollector<JavaFileObject> collector) {
        boolean lambdas = units.stream().anyMatch(u -> u.methods().stream().anyMatch(AsyncMethod::isLambda));
        // As in 0.4.0 first. Only if that fails, with the helper that lets an async lambda without a value be an empty
        // stream: its intersection result type changes inference and overload resolution of calls around lambdas.
        Result first = attribute(units, files, Desugarer.HELPER_SOURCE, !lambdas);
        if (!lambdas || first.errors().isEmpty()) {
            return first;
        }
        return attribute(units, files, Desugarer.HELPER_SOURCE_STREAMS, true);
    }

    private static Result attribute(List<Unit> units, StandardJavaFileManager files, String helper, boolean refine) {
        JavaCompiler javac = systemCompiler();
        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        // By URI: javac wraps the file objects it is given, so identity does not survive.
        Map<URI, Unit> unitsBySource = new HashMap<>();
        Map<Unit, OffsetMap> maps = new IdentityHashMap<>();
        Map<Unit, String> texts = new IdentityHashMap<>();
        List<JavaFileObject> sources = new ArrayList<>();
        for (Unit u : units) {
            OffsetMap map = Desugarer.desugar(u.parsed(), u.methods());
            String text = map.apply();
            JavaFileObject file = new Source(u.outputPath(), text);
            maps.put(u, map);
            texts.put(u, text);
            unitsBySource.put(file.toUri(), u);
            sources.add(file);
        }
        sources.add(new Source(Desugarer.HELPER_PATH, helper));

        try {
            JavacTask task = (JavacTask) javac.getTask(null, files, collector,
                    List.of("-proc:none", "-implicit:none", "-Xlint:none"), null, sources);
            Iterable<? extends CompilationUnitTree> trees = task.parse();
            task.analyze();

            List<Diagnostic> errors = new ArrayList<>();
            for (javax.tools.Diagnostic<? extends JavaFileObject> d : collector.getDiagnostics()) {
                if (d.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                    errors.add(toDiagnostic(d, unitsBySource, maps));
                }
            }
            if (!errors.isEmpty()) {
                return new Result(List.of(), refine ? refineLambdaErrors(units, files, errors, unitsBySource) : errors);
            }

            Map<Unit, SemanticModel> models = new IdentityHashMap<>();
            List<Diagnostic> targetErrors = new ArrayList<>();
            for (CompilationUnitTree cu : trees) {
                Unit u = unitsBySource.get(cu.getSourceFile().toUri());
                if (u != null) {
                    Collector collector2 = new Collector(task, cu, u, maps.get(u), texts.get(u), Map.of());
                    SemanticModel model = collector2.collect();
                    Map<Element, SemanticModel.TypeRename> clashing = collector2.clashingLocalClasses();
                    if (!clashing.isEmpty()) {
                        // The local classes that are moved to the top of their body get names that do not clash.
                        collector2 = new Collector(task, cu, u, maps.get(u), texts.get(u), clashing);
                        model = collector2.collect();
                    }
                    models.put(u, model);
                    targetErrors.addAll(collector2.targetErrors);
                }
            }
            if (!targetErrors.isEmpty()) {
                return new Result(List.of(), targetErrors);
            }
            return new Result(units.stream().map(models::get).toList(), List.of());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * An error inside an async lambda may come from the target type of the lambda, for example a {@code Consumer}
     * that returns nothing. The sources are attributed again with the bodies of the lambdas replaced by a probe, which
     * compiles for any target that returns a {@code CompletableFuture}; an error left inside a lambda then is
     * about its target, and is reported as such, instead of the errors that follow from it in the body.
     */
    private static List<Diagnostic> refineLambdaErrors(List<Unit> units, StandardJavaFileManager files,
                                                       List<Diagnostic> errors, Map<URI, Unit> unitsBySource) {
        if (units.stream().noneMatch(u -> u.methods().stream().anyMatch(AsyncMethod::isLambda))) {
            return errors;
        }
        Map<AsyncMethod, Diagnostic> wrongTarget = new java.util.LinkedHashMap<>();
        Map<AsyncMethod, Unit> owners = new IdentityHashMap<>();
        int deepest = 0;
        for (Unit u : units) {
            for (AsyncMethod m : u.methods()) {
                if (m.isLambda()) {
                    deepest = Math.max(deepest, Desugarer.lambdaDepth(m, u.methods()));
                }
            }
        }
        // Level by level: the lambdas around the ones probed keep their bodies, so that a wrong target of a nested
        // lambda is found too. The lambdas inside one with a wrong target are left alone: their errors follow from it.
        Map<AsyncMethod, Unit> streamTargets = new IdentityHashMap<>();
        for (int depth = 0; depth <= deepest; depth++) {
            probeLevel(units, files, depth, wrongTarget, owners, streamTargets);
        }
        if (wrongTarget.isEmpty() && streamTargets.isEmpty()) {
            return errors;
        }
        List<Diagnostic> result = new ArrayList<>();
        List<Diagnostic> added = new ArrayList<>();
        // A lambda without 'yield return' whose target returns a Flow.Publisher can only be an empty stream: a value
        // is not allowed, and javac's message about it is about the CompletableFuture that the view returns.
        List<Object[]> streamValues = new ArrayList<>(); // {Unit, start, end}
        for (Map.Entry<AsyncMethod, Unit> s : streamTargets.entrySet()) {
            AsyncMethod m = s.getKey();
            Unit u = s.getValue();
            if (wrongTarget.containsKey(m) || insideWrongTarget(m, u.methods(), wrongTarget)) {
                continue;
            }
            String file = u.parsed().source().name();
            if (m.expressionBody() != null) {
                Token at = m.name();
                added.add(Diagnostic.error(DiagnosticCode.EXPRESSION_BODY_STREAM, file, at.getLine(),
                        at.getCharPositionInLine() + 1, STREAM_EXPRESSION_MESSAGE));
                streamValues.add(new Object[] {u, m.expressionBody().getStart().getStartIndex(),
                        m.expressionBody().getStop().getStopIndex() + 1});
            }
            for (var r : m.returns()) {
                if (!r.expression().isEmpty()) {
                    Token at = r.RETURN().getSymbol();
                    added.add(Diagnostic.error(DiagnosticCode.RETURN_VALUE_IN_VOID_ASYNC, file, at.getLine(),
                            at.getCharPositionInLine() + 1, STREAM_RETURN_MESSAGE));
                    streamValues.add(new Object[] {u, r.getStart().getStartIndex(), r.getStop().getStopIndex() + 1});
                }
            }
        }
        for (Diagnostic e : errors) {
            boolean covered = false;
            for (Map.Entry<AsyncMethod, Unit> o : owners.entrySet()) {
                Unit u = o.getValue();
                covered |= e.source().equals(u.parsed().source().name()) && inside(u, o.getKey(), offsetOf(u, e));
            }
            for (Object[] v : streamValues) {
                Unit u = (Unit) v[0];
                int at = offsetOf(u, e);
                covered |= e.source().equals(u.parsed().source().name()) && at >= (int) v[1] && at <= (int) v[2];
            }
            if (!covered) {
                result.add(e);
            }
        }
        result.addAll(added);
        wrongTarget.forEach((m, e) -> result.add(Diagnostic.error(DiagnosticCode.ASYNC_LAMBDA_TARGET,
                owners.get(m).parsed().source().name(), m.name().getLine(), m.name().getCharPositionInLine() + 1,
                (m.stream() ? STREAM_TARGET_MESSAGE : TARGET_MESSAGE) + ": "
                        + e.message().replaceFirst("^javac: ", ""))));
        return result;
    }

    /** Attributes the sources with the async lambdas at {@code depth} probed; adds those that have an error left. */
    private static void probeLevel(List<Unit> units, StandardJavaFileManager files, int depth,
                                   Map<AsyncMethod, Diagnostic> wrongTarget, Map<AsyncMethod, Unit> owners,
                                   Map<AsyncMethod, Unit> streamTargets) {
        Map<URI, Unit> probeUnits = new HashMap<>();
        Map<Unit, OffsetMap> maps = new IdentityHashMap<>();
        List<JavaFileObject> sources = new ArrayList<>();
        for (Unit u : units) {
            OffsetMap map = Desugarer.desugar(u.parsed(), u.methods(), Set.of(), List.of(), depth);
            JavaFileObject file = new Source(u.outputPath(), map.apply());
            maps.put(u, map);
            probeUnits.put(file.toUri(), u);
            sources.add(file);
        }
        sources.add(new Source(Desugarer.HELPER_PATH, Desugarer.HELPER_SOURCE_STREAMS));
        DiagnosticCollector<JavaFileObject> probe = new DiagnosticCollector<>();
        try {
            JavacTask task = (JavacTask) systemCompiler().getTask(null, files, probe,
                    List.of("-proc:none", "-implicit:none", "-Xlint:none"), null, sources);
            Iterable<? extends CompilationUnitTree> parsed = task.parse();
            task.analyze();
            recordStreamTargets(task, parsed, units, probeUnits, maps, depth, streamTargets);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Diagnostic> probeErrors = new ArrayList<>();
        for (javax.tools.Diagnostic<? extends JavaFileObject> d : probe.getDiagnostics()) {
            if (d.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                probeErrors.add(toDiagnostic(d, probeUnits, maps));
            }
        }
        for (Unit u : units) {
            for (AsyncMethod m : u.methods()) {
                if (!m.isLambda() || Desugarer.lambdaDepth(m, u.methods()) != depth
                        || insideWrongTarget(m, u.methods(), wrongTarget)) {
                    continue;
                }
                for (Diagnostic e : probeErrors) {
                    int at = offsetOf(u, e);
                    // An error in the parameters, such as an unknown type, is not about the target: javac reports that at the
                    // start of the lambda.
                    boolean inParameters = at > m.parameters().getStart().getStartIndex()
                            && at <= m.parameters().getStop().getStopIndex();
                    if (!inParameters && e.source().equals(u.parsed().source().name()) && inside(u, m, at)) {
                        wrongTarget.putIfAbsent(m, e);
                        owners.put(m, u);
                    }
                }
            }
        }
    }

    /** Records the lambdas without {@code yield return} at {@code depth} whose target returns a {@code Flow.Publisher}. */
    private static void recordStreamTargets(JavacTask task, Iterable<? extends CompilationUnitTree> parsed,
                                            List<Unit> units, Map<URI, Unit> probeUnits, Map<Unit, OffsetMap> maps,
                                            int depth, Map<AsyncMethod, Unit> streamTargets) {
        Trees trees = Trees.instance(task);
        SourcePositions positions = trees.getSourcePositions();
        for (CompilationUnitTree cu : parsed) {
            Unit u = probeUnits.get(cu.getSourceFile().toUri());
            if (u == null) {
                continue;
            }
            Map<Integer, AsyncMethod> lambdas = new HashMap<>();
            for (AsyncMethod m : u.methods()) {
                if (m.isLambda() && !m.stream() && Desugarer.lambdaDepth(m, u.methods()) == depth) {
                    lambdas.put(maps.get(u).toDerived(m.parameters().getStart().getStartIndex()), m);
                }
            }
            if (lambdas.isEmpty()) {
                continue;
            }
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitLambdaExpression(LambdaExpressionTree lambda, Void unused) {
                    AsyncMethod m = lambdas.get((int) positions.getStartPosition(cu, lambda));
                    if (m != null && trees.getTypeMirror(getCurrentPath()) instanceof DeclaredType target
                            && lambdaTarget(trees, task.getTypes(), task.getElements(), getCurrentPath()).stream()) {
                        streamTargets.put(m, u);
                    }
                    return super.visitLambdaExpression(lambda, unused);
                }
            }.scan(cu, null);
        }
    }

    private static boolean insideWrongTarget(AsyncMethod m, List<AsyncMethod> all,
                                             Map<AsyncMethod, Diagnostic> wrongTarget) {
        for (AsyncMethod b = AsyncValidator.enclosingBody(m, all); b != null; b = AsyncValidator.enclosingBody(b, all)) {
            if (wrongTarget.containsKey(b)) {
                return true;
            }
        }
        return false;
    }

    static final String TARGET_MESSAGE = "the target type of an async lambda must be a functional interface whose"
            + " method returns CompletableFuture<T>, CompletionStage<T> or Flow.Publisher<T>";

    static final String STREAM_EXPRESSION_MESSAGE = "an async lambda whose target returns a Flow.Publisher needs a block body:"
            + " a stream cannot return a value, so an expression body has no meaning; emit items with 'yield return e;'";

    static final String STREAM_CANCELLABLE_MESSAGE = "an async lambda whose target returns a Flow.Publisher cannot be"
            + " declared 'async(cancellable)': the subscription's cancel() already stops it";

    static final String STREAM_RETURN_MESSAGE = "cannot return a value from an async lambda whose target returns a"
            + " Flow.Publisher: emit an item with 'yield return e;', end the stream with 'return;'";

    static final String STREAM_TARGET_MESSAGE = "the target type of an async lambda with 'yield return' must be a"
            + " functional interface whose method returns Flow.Publisher<T>, with a type argument that is not a wildcard";

    private static boolean insideLambda(AsyncMethod m, List<AsyncMethod> all) {
        for (AsyncMethod b = AsyncValidator.enclosingBody(m, all); b != null; b = AsyncValidator.enclosingBody(b, all)) {
            if (b.isLambda()) {
                return true;
            }
        }
        return false;
    }

    private static boolean inside(Unit u, AsyncMethod m, int offset) {
        return m.declaration().getStop() != null && offset >= m.declaration().getStart().getStartIndex()
                && offset <= m.declaration().getStop().getStopIndex() + 1;
    }

    /** The offset in the source of the unit that a diagnostic points at. */
    private static int offsetOf(Unit u, Diagnostic d) {
        String text = u.parsed().source().text();
        int offset = 0;
        for (int line = 1; line < d.line() && offset < text.length(); offset++) {
            if (text.charAt(offset) == '\n') {
                line++;
            }
        }
        return Math.min(offset + Math.max(d.column() - 1, 0), text.length());
    }

    private static Diagnostic toDiagnostic(javax.tools.Diagnostic<? extends JavaFileObject> d,
                                           Map<URI, Unit> unitsBySource, Map<Unit, OffsetMap> maps) {
        String message = "javac: " + d.getMessage(Locale.ROOT);
        DiagnosticCode code = DiagnosticCode.JAVA;
        if (message.contains(Desugarer.NOT_A_PUBLISHER)) {
            code = DiagnosticCode.FOR_AWAIT_SOURCE;
            message = Desugarer.FOR_AWAIT_MESSAGE;
        }
        Unit u = d.getSource() == null ? null : unitsBySource.get(d.getSource().toUri());
        if (u == null && d.getSource() != null && d.getLineNumber() > 0) {
            // A file of the source path that javac read for a type the sources use.
            return Diagnostic.error(DiagnosticCode.JAVA, d.getSource().getName(), (int) d.getLineNumber(),
                    (int) Math.max(1, d.getColumnNumber()), message);
        }
        if (u == null || d.getPosition() == javax.tools.Diagnostic.NOPOS) {
            String name = u != null ? u.parsed().source().name() : "javac";
            return Diagnostic.error(DiagnosticCode.JAVA, name, 1, 1, message);
        }
        String text = u.parsed().source().text();
        int offset = Math.min(maps.get(u).toOriginal((int) d.getPosition()), text.length());
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < offset; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return Diagnostic.error(code, u.parsed().source().name(), line, offset - lineStart + 1, message);
    }

    /**
     * The check of the target type of an async lambda: its problem, or the {@code T} of its
     * {@code CompletableFuture<T>}, or the item type {@code T} of its {@code Flow.Publisher<T>} (then {@code stream}).
     */
    record LambdaTarget(String problem, TypeMirror argument, boolean stream) {
    }

    static LambdaTarget lambdaTarget(Trees trees, Types types, javax.lang.model.util.Elements elements, TreePath path) {
        TypeMirror target = trees.getTypeMirror(path);
        TypeMirror returned = target instanceof DeclaredType d ? descriptorReturn(types, elements, d) : null;
        boolean stream = returned instanceof DeclaredType p && p.asElement() instanceof TypeElement pe
                && pe.getQualifiedName().contentEquals("java.util.concurrent.Flow.Publisher");
        if (!(returned instanceof DeclaredType future) || !(future.asElement() instanceof TypeElement te)
                || !(stream || te.getQualifiedName().contentEquals("java.util.concurrent.CompletableFuture")
                        || te.getQualifiedName().contentEquals("java.util.concurrent.CompletionStage"))
                || future.getTypeArguments().size() != 1) {
            return new LambdaTarget(TARGET_MESSAGE + ", found '" + (returned != null ? returned : target)
                    + "' as the result", null, false);
        }
        TypeMirror argument = future.getTypeArguments().get(0);
        if (argument.getKind() == TypeKind.WILDCARD) {
            return new LambdaTarget(TARGET_MESSAGE + " with a type argument that is not a wildcard, found '"
                    + returned + "'", null, false);
        }
        return new LambdaTarget(null, argument, stream);
    }

    /** The return type of the single abstract method of a functional interface type, as a member of it. */
    private static TypeMirror descriptorReturn(Types types, javax.lang.model.util.Elements elements, DeclaredType type) {
        if (!(type.asElement() instanceof TypeElement te)) {
            return null;
        }
        List<ExecutableElement> abstractMethods = new ArrayList<>();
        for (Element member : elements.getAllMembers(te)) {
            if (member instanceof ExecutableElement m && m.getKind() == ElementKind.METHOD
                    && m.getModifiers().contains(Modifier.ABSTRACT) && !isObjectMethod(m)) {
                abstractMethods.add(m);
            }
        }
        abstractMethods.removeIf(a -> abstractMethods.stream()
                .anyMatch(b -> b != a && elements.overrides(b, a, te)));
        if (abstractMethods.size() != 1) {
            return null;
        }
        return ((ExecutableType) types.asMemberOf(type, abstractMethods.get(0))).getReturnType();
    }

    private static boolean isObjectMethod(ExecutableElement m) {
        String name = m.getSimpleName().toString();
        int parameters = m.getParameters().size();
        return name.equals("equals") && parameters == 1 || name.equals("hashCode") && parameters == 0
                || name.equals("toString") && parameters == 0;
    }

    /** Collects the facts about the async methods of one compilation unit. */
    private static final class Collector extends TreePathScanner<Void, Void> {
        private final Trees trees;
        private final Types types;
        private final TypeElement iterable;
        private final SourcePositions positions;
        private final CompilationUnitTree cu;
        private final OffsetMap map;
        private final String derived;
        private final Set<Integer> asyncBodies = new HashSet<>(); // derived start offsets
        private final Deque<Boolean> inAsync = new ArrayDeque<>();
        private final Map<Integer, AsyncMethod> asyncLambdas = new HashMap<>(); // by derived offset of the parameters
        private final Map<Integer, SemanticModel.LambdaResult> lambdaResults = new HashMap<>();
        final List<Diagnostic> targetErrors = new ArrayList<>();
        private final Unit unit;
        private final javax.lang.model.util.Elements elements;

        private final Map<Element, SemanticModel.Variable> variables = new HashMap<>();
        private final Map<Integer, Optional<String>> awaitTypes = new HashMap<>();
        private final Map<Integer, SemanticModel.Variable> declarations = new HashMap<>();
        private final Map<Integer, SemanticModel.Variable> references = new HashMap<>();
        private final Map<Long, Optional<String>> expressionTypes = new HashMap<>();
        private final Set<Long> typeNames = new HashSet<>();
        private final Map<Long, Optional<String>> iterableElementTypes = new HashMap<>();
        private final Set<Long> constantNames = new HashSet<>();
        private final Map<Integer, SemanticModel.Kept> awaitKept = new HashMap<>();
        private final Map<Long, SemanticModel.Kept> expressionKept = new HashMap<>();
        private final Set<Long> unreachableReceivers = new HashSet<>();
        /** The local classes that are given another name, by element, and the offsets of what names them. */
        private final Map<Element, SemanticModel.TypeRename> renames;
        private final Map<Integer, SemanticModel.TypeRename> typeRenames = new HashMap<>();
        /** The local classes of the async bodies that a move to the top of the body could clash: {Element, body}. */
        private final List<Object[]> localClasses = new ArrayList<>();
        private final List<Object[]> typeUses = new ArrayList<>(); // {Element, start of the body}
        /** How many class bodies, anonymous ones too, are open inside the async body being scanned. */
        private int classDepth;
        /** The start of the body of the innermost async method or lambda being scanned. */
        private int innerBodyStart = -1;
        /** The derived offsets of the body of the async method being scanned. */
        private int bodyStart = -1;
        private int bodyEnd = -1;
        /** The body of the async method being scanned, where the generated fields and temporaries are declared. */
        private Scope scope;
        private final Map<TypeElement, Boolean> accessible = new HashMap<>();

        Collector(JavacTask task, CompilationUnitTree cu, Unit unit, OffsetMap map, String derived,
                  Map<Element, SemanticModel.TypeRename> renames) {
            this.renames = renames;
            this.trees = Trees.instance(task);
            this.types = task.getTypes();
            this.iterable = task.getElements().getTypeElement("java.lang.Iterable");
            this.positions = trees.getSourcePositions();
            this.cu = cu;
            this.map = map;
            this.derived = derived;
            this.unit = unit;
            this.elements = task.getElements();
            for (AsyncMethod m : unit.methods()) {
                if (m.isLambda()) {
                    asyncLambdas.put(map.toDerived(m.parameters().getStart().getStartIndex()), m);
                } else {
                    asyncBodies.add(map.toDerived(m.body().getStart().getStartIndex()));
                }
            }
        }

        SemanticModel collect() {
            inAsync.push(false);
            scan(cu, null);
            return new SemanticModel(awaitTypes, declarations, references, expressionTypes, typeNames,
                    iterableElementTypes, constantNames, lambdaResults, awaitKept, expressionKept,
                    unreachableReceivers, typeRenames);
        }

        /**
         * The local classes whose simple name is, somewhere else in their async body, that of another type or of
         * another local class that is not inside a class: moving them to the top of the body would change what the
         * name means there. Each gets a name of its own.
         */
        Map<Element, SemanticModel.TypeRename> clashingLocalClasses() {
            Map<Element, SemanticModel.TypeRename> clashing = new java.util.LinkedHashMap<>();
            for (int i = 0; i < localClasses.size(); i++) {
                Object[] local = localClasses.get(i);
                Element cls = (Element) local[0];
                boolean clash = false;
                for (int k = 0; k < localClasses.size() && !clash; k++) {
                    Object[] other = localClasses.get(k);
                    clash = k != i && other[1].equals(local[1])
                            && ((Element) other[0]).getSimpleName().equals(cls.getSimpleName());
                }
                for (Object[] u : typeUses) {
                    Element use = (Element) u[0];
                    clash |= u[1].equals(local[1]) && !use.equals(cls)
                            && use.getSimpleName().equals(cls.getSimpleName());
                }
                if (clash) {
                    clashing.put(cls, new SemanticModel.TypeRename(i + 1, cls.getSimpleName() + "$" + (i + 1)));
                }
            }
            return clashing;
        }

        private boolean active() {
            return inAsync.peek();
        }

        @Override
        public Void visitMethod(MethodTree method, Void unused) {
            // The async body block is nested in the desugared try; its original '{' marks the method.
            boolean async = method.getBody() != null && containsAsyncBody(method);
            if (async && !active()) {
                scope = trees.getScope(new TreePath(getCurrentPath(), method.getBody()));
                bodyStart = (int) positions.getStartPosition(cu, method.getBody());
                bodyEnd = (int) positions.getEndPosition(cu, method.getBody());
                accessible.clear();
            }
            inAsync.push(active() || async);
            int savedInner = innerBodyStart;
            int savedDepth = classDepth;
            if (async) {
                innerBodyStart = (int) positions.getStartPosition(cu, method.getBody());
                classDepth = 0;
            }
            try {
                return super.visitMethod(method, unused);
            } finally {
                innerBodyStart = savedInner;
                classDepth = savedDepth;
                inAsync.pop();
            }
        }

        @Override
        public Void visitLambdaExpression(LambdaExpressionTree lambda, Void unused) {
            AsyncMethod async = asyncLambdas.get((int) positions.getStartPosition(cu, lambda));
            if (async != null && !active()) {
                scope = trees.getScope(new TreePath(getCurrentPath(), lambda.getBody()));
                bodyStart = (int) positions.getStartPosition(cu, lambda.getBody());
                bodyEnd = (int) positions.getEndPosition(cu, lambda.getBody());
                accessible.clear();
            }
            int savedInner = innerBodyStart;
            int savedDepth = classDepth;
            if (async != null) {
                innerBodyStart = (int) positions.getStartPosition(cu, lambda.getBody());
                classDepth = 0;
                recordLambdaResult(async, new TreePath(getCurrentPath(), lambda));
            }
            inAsync.push(active() || async != null);
            try {
                return super.visitLambdaExpression(lambda, unused);
            } finally {
                innerBodyStart = savedInner;
                classDepth = savedDepth;
                inAsync.pop();
            }
        }

        @Override
        public Void visitClass(com.sun.source.tree.ClassTree tree, Void unused) {
            if (active()) {
                Element element = trees.getElement(getCurrentPath());
                if (element instanceof TypeElement type
                        && type.getNestingKind() == javax.lang.model.element.NestingKind.LOCAL) {
                    if (classDepth == 0) {
                        localClasses.add(new Object[] {type, bodyStart});
                    }
                    SemanticModel.TypeRename rename = renames.get(type);
                    int name = rename == null ? -1 : findClassName(tree, type.getSimpleName().toString());
                    if (name >= 0) {
                        typeRenames.put(map.toOriginal(name), rename);
                    }
                }
            }
            classDepth++;
            try {
                return super.visitClass(tree, unused);
            } finally {
                classDepth--;
            }
        }

        /** The derived offset of the name of a class: the word after its {@code class}, {@code record}, ... keyword. */
        private int findClassName(com.sun.source.tree.ClassTree tree, String name) {
            int i = (int) positions.getStartPosition(cu, tree);
            int limit = (int) Math.min(positions.getEndPosition(cu, tree), derived.length());
            boolean keyword = false;
            while (i >= 0 && i < limit) {
                char c = derived.charAt(i);
                if (derived.startsWith("//", i)) {
                    int eol = derived.indexOf((char) 10, i);
                    i = eol < 0 ? limit : eol + 1;
                } else if (derived.startsWith("/*", i)) {
                    int close = derived.indexOf("*/", i + 2);
                    i = close < 0 ? limit : close + 2;
                } else if (Character.isJavaIdentifierStart(c)) {
                    int j = i;
                    while (j < limit && Character.isJavaIdentifierPart(derived.charAt(j))) {
                        j++;
                    }
                    String word = derived.substring(i, j);
                    if (keyword && word.equals(name)) {
                        return i;
                    }
                    keyword = (word.equals("class") || word.equals("interface") || word.equals("enum")
                            || word.equals("record")) && (i == 0 || derived.charAt(i - 1) != (char) 64);
                    i = j;
                } else {
                    i++;
                }
            }
            return -1;
        }

        /** The types whose members named like the invoked one can be what a call of it means. */
        private List<TypeElement> callSites(ExecutableElement invoked, TypeMirror receiver, TreePath from) {
            List<TypeElement> sites = new ArrayList<>();
            if (invoked.getEnclosingElement() instanceof TypeElement owner) {
                sites.add(owner);
            }
            if (receiver instanceof DeclaredType d && d.asElement() instanceof TypeElement t) {
                sites.add(t);
            }
            for (TreePath p = from; p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof com.sun.source.tree.ClassTree
                        && trees.getElement(p) instanceof TypeElement t) {
                    sites.add(t);
                }
            }
            return sites;
        }


        /** The {@code T} of the {@code CompletableFuture<T>} that the functional interface of the lambda returns. */
        private void recordLambdaResult(AsyncMethod lambda, TreePath path) {
            Token at = lambda.name();
            LambdaTarget target = lambdaTarget(trees, types, elements, path);
            String problem = target.problem();
            DiagnosticCode code = DiagnosticCode.ASYNC_LAMBDA_TARGET;
            if (lambda.stream() && (problem != null || !target.stream())) {
                problem = STREAM_TARGET_MESSAGE;
            } else if (problem == null && target.stream() && lambda.expressionBody() != null) {
                problem = STREAM_EXPRESSION_MESSAGE;
                code = DiagnosticCode.EXPRESSION_BODY_STREAM;
            } else if (problem == null && target.stream()
                    && lambda.returns().stream().anyMatch(r -> !r.expression().isEmpty())) {
                problem = STREAM_RETURN_MESSAGE;
                code = DiagnosticCode.RETURN_VALUE_IN_VOID_ASYNC;
            } else if (problem == null && target.stream() && lambda.cancellable()) {
                problem = STREAM_CANCELLABLE_MESSAGE;
                code = DiagnosticCode.CANCELLABLE_ON_STREAM;
            }
            if (problem != null) {
                targetErrors.add(Diagnostic.error(code, unit.parsed().source().name(),
                        at.getLine(), at.getCharPositionInLine() + 1, problem));
                return;
            }
            TypeMirror argument = target.argument();
            boolean isVoid = argument instanceof DeclaredType v && v.asElement() instanceof TypeElement ve
                    && ve.getQualifiedName().contentEquals("java.lang.Void");
            lambdaResults.put(at.getStartIndex(), new SemanticModel.LambdaResult(print(argument), isVoid,
                    target.stream()));
        }

        /** The desugarer wraps an async body as {@code { try BODY ... }} or {@code { try { if (true) BODY } ... }}. */
        private boolean containsAsyncBody(MethodTree method) {
            List<? extends StatementTree> statements = method.getBody().getStatements();
            if (statements.isEmpty() || !(statements.get(0) instanceof TryTree t)) {
                return false;
            }
            BlockTree block = t.getBlock();
            if (asyncBodies.contains((int) positions.getStartPosition(cu, block))) {
                return true;
            }
            return block.getStatements().size() == 1 && block.getStatements().get(0) instanceof IfTree i
                    && i.getThenStatement() instanceof BlockTree inner
                    && asyncBodies.contains((int) positions.getStartPosition(cu, inner));
        }

        @Override
        public Void scan(Tree tree, Void unused) {
            if (tree instanceof ExpressionTree && active() && getCurrentPath() != null) {
                TypeMirror type = trees.getTypeMirror(new TreePath(getCurrentPath(), tree));
                Optional<String> printed = type == null ? Optional.empty() : print(type);
                expressionTypes.put(range(tree), printed);
                if (type != null && printed.isEmpty()) {
                    SemanticModel.Kept kept = kept(type);
                    if (kept != null) {
                        expressionKept.put(range(tree), kept);
                        if (kept.cast() == null && !isWeakUseSafe(tree, type)) {
                            unreachableReceivers.add(range(tree));
                        }
                    }
                }
            }
            return super.scan(tree, unused);
        }

        @Override
        public Void visitVariable(VariableTree variable, Void unused) {
            if (active()) {
                Element element = trees.getElement(getCurrentPath());
                if (element != null && LOCALS.contains(element.getKind())) {
                    int name = findName(variable);
                    if (name >= 0) {
                        declarations.put(map.toOriginal(name), variable(element, map.toOriginal(name)));
                    }
                }
            }
            return super.visitVariable(variable, unused);
        }

        @Override
        public Void visitIdentifier(IdentifierTree identifier, Void unused) {
            if (active()) {
                Element element = trees.getElement(getCurrentPath());
                if (element != null && LOCALS.contains(element.getKind())) {
                    references.put(original(identifier), variable(element, -1));
                } else if (isTypeOrPackage(element)) {
                    typeNames.add(range(identifier));
                    if (element.getKind() != ElementKind.PACKAGE) {
                        typeUses.add(new Object[] {element, bodyStart});
                    }
                    SemanticModel.TypeRename rename = renames.get(element);
                    if (rename != null) {
                        typeRenames.put(original(identifier), rename);
                    }
                }
                if (isConstant(element)) {
                    constantNames.add(range(identifier));
                }
            }
            return super.visitIdentifier(identifier, unused);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree select, Void unused) {
            if (active()) {
                Element element = trees.getElement(getCurrentPath());
                if (isTypeOrPackage(element)) {
                    typeNames.add(range(select));
                } else if (isConstant(element)) {
                    constantNames.add(range(select));
                }
                if (element != null && (element.getKind().isField() || element.getKind() == ElementKind.METHOD)
                        && !element.getModifiers().contains(Modifier.STATIC)) {
                    TypeMirror receiver = trees.getTypeMirror(new TreePath(getCurrentPath(), select.getExpression()));
                    if (receiver != null && receiver.getKind() != TypeKind.ERROR && print(receiver).isEmpty()
                            && !isReachable(element, receiver)) {
                        unreachableReceivers.add(range(select.getExpression()));
                    }
                }
            }
            return super.visitMemberSelect(select, unused);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
            Element method = trees.getElement(getCurrentPath());
            if (method != null && method.getSimpleName().contentEquals("await")
                    && method.getEnclosingElement() instanceof TypeElement owner
                    && owner.getQualifiedName().contentEquals(Desugarer.HELPER_CLASS)) {
                TypeMirror result = trees.getTypeMirror(getCurrentPath());
                Optional<String> printed = print(result);
                awaitTypes.put(original(invocation), printed);
                if (printed.isEmpty()) {
                    SemanticModel.Kept kept = kept(result);
                    if (kept != null) {
                        awaitKept.put(original(invocation), kept);
                    }
                }
            }
            return super.visitMethodInvocation(invocation, unused);
        }

        @Override
        public Void visitEnhancedForLoop(EnhancedForLoopTree loop, Void unused) {
            if (active()) {
                TypeMirror type = trees.getTypeMirror(new TreePath(getCurrentPath(), loop.getExpression()));
                if (type != null && type.getKind() != TypeKind.ARRAY && type.getKind() != TypeKind.ERROR) {
                    iterableElementTypes.put(range(loop.getExpression()), iterableElement(type));
                }
            }
            return super.visitEnhancedForLoop(loop, unused);
        }

        private SemanticModel.Variable variable(Element element, int declarationOffset) {
            SemanticModel.Variable existing = variables.get(element);
            if (existing != null && (declarationOffset < 0 || existing.declarationOffset() >= 0)) {
                return existing;
            }
            int id = existing != null ? existing.id() : variables.size();
            Optional<String> printed = printVariableType(element.asType());
            SemanticModel.Variable v = new SemanticModel.Variable(id, element.getSimpleName().toString(),
                    printed, element.getKind(), declarationOffset, isConstant(element),
                    printed.isEmpty() ? kept(variableMirror(element.asType())) : null);
            variables.put(element, v);
            return v;
        }

        /** A multi-catch parameter has a union type; its members are those of the least common superclass. */
        private Optional<String> printVariableType(TypeMirror type) {
            if (type.getKind() != TypeKind.UNION) {
                return print(type);
            }
            List<? extends TypeMirror> alternatives = ((UnionType) type).getAlternatives();
            TypeMirror candidate = alternatives.get(0);
            while (!allSubtypes(alternatives, candidate)) {
                candidate = types.directSupertypes(candidate).get(0);
            }
            return print(candidate);
        }

        private boolean allSubtypes(List<? extends TypeMirror> alternatives, TypeMirror candidate) {
            return alternatives.stream().allMatch(a -> types.isSubtype(a, candidate));
        }

        private Optional<String> iterableElement(TypeMirror type) {
            Deque<TypeMirror> pending = new ArrayDeque<>(List.of(type));
            while (!pending.isEmpty()) {
                TypeMirror t = pending.pop();
                if (t instanceof DeclaredType d && d.asElement().equals(iterable)) {
                    if (d.getTypeArguments().isEmpty()) {
                        return Optional.of("java.lang.Object");
                    }
                    TypeMirror arg = d.getTypeArguments().get(0);
                    if (arg instanceof WildcardType w) {
                        return w.getExtendsBound() != null ? print(w.getExtendsBound())
                                : Optional.of("java.lang.Object");
                    }
                    return print(arg);
                }
                if (t instanceof TypeVariable v) {
                    pending.add(v.getUpperBound());
                } else if (t instanceof IntersectionType i) {
                    pending.addAll(i.getBounds());
                } else {
                    pending.addAll(types.directSupertypes(t));
                }
            }
            return Optional.empty();
        }

        private Optional<String> print(TypeMirror type) {
            return TypePrinter.print(type, this::isAccessible, this::isNameableLocal,
                    e -> renames.containsKey(e) ? renames.get(e).name() : e.getSimpleName().toString());
        }

        /** The type a multi-catch parameter is kept as, as {@link #printVariableType} prints it. */
        private TypeMirror variableMirror(TypeMirror type) {
            if (type.getKind() != TypeKind.UNION) {
                return type;
            }
            List<? extends TypeMirror> alternatives = ((UnionType) type).getAlternatives();
            TypeMirror candidate = alternatives.get(0);
            while (!allSubtypes(alternatives, candidate)) {
                candidate = types.directSupertypes(candidate).get(0);
            }
            return candidate;
        }

        private static boolean isStreamWrapper(LambdaExpressionTree lambda) {
            return lambda.getParameters().size() == 1
                    && lambda.getParameters().get(0).getName().toString().startsWith("javaasync$sink");
        }

        /**
         * Whether a local class is declared in the body being scanned, or in the body of an async lambda or method
         * inside it, with no other lambda or class in between: the state machine of that body declares it before its
         * frame, so its simple name is in scope for what the frame keeps.
         */
        private boolean isNameableLocal(TypeElement type) {
            if (bodyStart < 0) {
                return false;
            }
            TreePath path = trees.getPath(type);
            if (path == null) {
                return false;
            }
            long start = positions.getStartPosition(cu, path.getLeaf());
            if (start < bodyStart || start >= bodyEnd) {
                return false;
            }
            for (TreePath p = path.getParentPath(); p != null; p = p.getParentPath()) {
                com.sun.source.tree.Tree t = p.getLeaf();
                if (t instanceof LambdaExpressionTree lambda) {
                    if (isStreamWrapper(lambda)) {
                        continue; // the lambda of the desugared view that holds the body of a stream lambda
                    }
                    return asyncLambdas.containsKey((int) positions.getStartPosition(cu, lambda))
                            && (int) positions.getStartPosition(cu, lambda.getBody()) == innerBodyStart;
                }
                if (t instanceof MethodTree method) {
                    return method.getBody() != null && containsAsyncBody(method)
                            && (int) positions.getStartPosition(cu, method.getBody()) == innerBodyStart;
                }
                if (t instanceof com.sun.source.tree.ClassTree || t instanceof com.sun.source.tree.NewClassTree) {
                    return false;
                }
            }
            return false;
        }

        /**
         * How to keep a value of a type that cannot be written: as the nearest type that can (for an intersection
         * type, its first bound), cast back to the intersection where it is read. Null if there is no such type.
         */
        private SemanticModel.Kept kept(TypeMirror type) {
            TypeMirror nearest = nearest(type, 0);
            Optional<String> printed = nearest == null ? Optional.empty() : print(nearest);
            if (printed.isEmpty()) {
                return null;
            }
            String cast = null;
            TypeMirror t = type;
            while (t instanceof TypeVariable v && v.toString().startsWith("capture#")) {
                t = v.getUpperBound();
            }
            if (t instanceof IntersectionType i) {
                List<String> bounds = new ArrayList<>();
                for (TypeMirror b : i.getBounds()) {
                    Optional<String> bound = print(b);
                    if (bound.isEmpty()) {
                        bounds = null;
                        break;
                    }
                    bounds.add(bound.get());
                }
                cast = bounds == null ? null : String.join(" & ", bounds);
            }
            return new SemanticModel.Kept(printed.get(), cast);
        }

        /** The nearest type that can be written: the type itself, or its first bound or nearest supertype. */
        private TypeMirror nearest(TypeMirror type, int depth) {
            if (depth > 8) {
                return null;
            }
            if (print(type).isPresent()) {
                return type;
            }
            switch (type.getKind()) {
                case ARRAY: {
                    TypeMirror component = nearest(((javax.lang.model.type.ArrayType) type).getComponentType(), depth + 1);
                    return component == null ? null : types.getArrayType(component);
                }
                case INTERSECTION:
                    return nearest(((IntersectionType) type).getBounds().get(0), depth + 1);
                case TYPEVAR:
                    return nearest(((TypeVariable) type).getUpperBound(), depth + 1);
                case DECLARED:
                    return nearestDeclared((DeclaredType) type, depth);
                default:
                    return null;
            }
        }

        private TypeMirror nearestDeclared(DeclaredType type, int depth) {
            TypeElement element = (TypeElement) type.asElement();
            boolean writable = switch (element.getNestingKind()) {
                case ANONYMOUS -> false;
                case LOCAL -> isNameableLocal(element);
                default -> isAccessible(element);
            };
            if (!writable) {
                // Its members are those of the nearest supertype that can be written, or of Object.
                for (TypeMirror s : types.directSupertypes(type)) {
                    if (s instanceof DeclaredType d && ((TypeElement) d.asElement()).getQualifiedName()
                            .contentEquals("java.lang.Object")) {
                        continue;
                    }
                    TypeMirror near = nearest(s, depth + 1);
                    if (near != null) {
                        return near;
                    }
                }
                return elements.getTypeElement("java.lang.Object").asType();
            }
            if (type.getEnclosingType().getKind() == TypeKind.DECLARED
                    && !((DeclaredType) type.getEnclosingType()).getTypeArguments().isEmpty()) {
                return null;
            }
            // Written, but not an argument: a wildcard bounded by the nearest type that can be written.
            List<TypeMirror> arguments = new ArrayList<>();
            for (TypeMirror a : type.getTypeArguments()) {
                if (a.getKind() == TypeKind.WILDCARD) {
                    WildcardType w = (WildcardType) a;
                    TypeMirror bound = w.getExtendsBound() == null ? null : nearest(w.getExtendsBound(), depth + 1);
                    if (w.getExtendsBound() != null && bound == null) {
                        return null;
                    }
                    arguments.add(print(a).isPresent() ? a : types.getWildcardType(bound, null));
                } else if (print(a).isPresent() || a.getKind() == TypeKind.TYPEVAR
                        && a.toString().startsWith("capture#")) {
                    arguments.add(a);
                } else {
                    TypeMirror near = nearest(a, depth + 1);
                    if (near == null) {
                        return null;
                    }
                    arguments.add(types.getWildcardType(near, null));
                }
            }
            return types.getDeclaredType(element, arguments.toArray(new TypeMirror[0]));
        }

        /**
         * Whether the value of an expression whose type cannot be written (kept as a weaker type, with no cast back)
         * means the same where it is used: the use is a statement, an assignment or initializer that the weaker type
         * fits, a cast, an {@code instanceof}, a comparison with null, a string concatenation, or a member select whose
         * result has the type it has for the real one. As an argument, or as the receiver of a member whose result
         * type depends on the type, it could pick another overload or infer another type, with no error.
         */
        private boolean isWeakUseSafe(Tree child, TypeMirror real) {
            TreePath parentPath = getCurrentPath();
            Tree c = child;
            while (parentPath != null && parentPath.getLeaf() instanceof com.sun.source.tree.ParenthesizedTree) {
                c = parentPath.getLeaf();
                parentPath = parentPath.getParentPath();
            }
            if (parentPath == null) {
                return false;
            }
            TypeMirror near = nearest(real, 0);
            if (near == null) {
                return false;
            }
            Tree parent = parentPath.getLeaf();
            if (parent instanceof com.sun.source.tree.ExpressionStatementTree) {
                return true;
            }
            if (parent instanceof com.sun.source.tree.AssignmentTree a) {
                if (a.getVariable() == c) {
                    return true;
                }
                return fits(near, trees.getTypeMirror(new TreePath(parentPath, a.getVariable())));
            }
            if (parent instanceof VariableTree v && v.getInitializer() == c) {
                return fits(near, trees.getTypeMirror(parentPath));
            }
            if (parent instanceof com.sun.source.tree.TypeCastTree cast) {
                TypeMirror target = trees.getTypeMirror(new TreePath(parentPath, cast.getType()));
                return target != null && isCastable(near, target);
            }
            if (parent instanceof com.sun.source.tree.InstanceOfTree i && i.getExpression() == c
                    && i.getType() != null) {
                TypeMirror target = trees.getTypeMirror(new TreePath(parentPath, i.getType()));
                return target != null && target.getKind() != TypeKind.ERROR && isCastable(near, target);
            }
            if (parent instanceof com.sun.source.tree.BinaryTree b) {
                if (b.getKind() == Tree.Kind.EQUAL_TO || b.getKind() == Tree.Kind.NOT_EQUAL_TO) {
                    Tree other = b.getLeftOperand() == c ? b.getRightOperand() : b.getLeftOperand();
                    return other.getKind() == Tree.Kind.NULL_LITERAL;
                }
                if (b.getKind() == Tree.Kind.PLUS) {
                    TypeMirror result = trees.getTypeMirror(parentPath);
                    return result instanceof DeclaredType d && d.asElement() instanceof TypeElement t
                            && t.getQualifiedName().contentEquals("java.lang.String");
                }
                return false;
            }
            if (parent instanceof MemberSelectTree select && select.getExpression() == c) {
                return isMemberResultSame(parentPath, select, real, near);
            }
            if (parent instanceof MethodInvocationTree call) {
                return isArgumentSafe(parentPath, call.getArguments(), c, real, near);
            }
            if (parent instanceof com.sun.source.tree.NewClassTree creation) {
                return isArgumentSafe(parentPath, creation.getArguments(), c, real, near);
            }
            return false;
        }

        /** Whether a cast between the two types is allowed, by their erasures (the javax.lang.model API has no test). */
        private boolean isCastable(TypeMirror from, TypeMirror to) {
            TypeMirror a = types.erasure(from);
            TypeMirror b = types.erasure(to);
            if (types.isSubtype(a, b) || types.isSubtype(b, a)) {
                return true;
            }
            if (types.asElement(a) instanceof TypeElement x && types.asElement(b) instanceof TypeElement y) {
                return x.getKind().isInterface() && !y.getModifiers().contains(Modifier.FINAL)
                        || y.getKind().isInterface() && !x.getModifiers().contains(Modifier.FINAL);
            }
            return false;
        }

        /**
         * Whether, as the argument of a call, the kept type applies to the same methods or constructors that the real
         * type does, so that the same one is chosen. Calls where inference or a variable arity could differ are not.
         */
        private boolean isArgumentSafe(TreePath callPath, List<? extends ExpressionTree> arguments, Tree c,
                                       TypeMirror real, TypeMirror near) {
            int index = -1;
            TypeMirror[] actual = new TypeMirror[arguments.size()];
            for (int i = 0; i < actual.length; i++) {
                ExpressionTree argument = arguments.get(i);
                Tree stripped = argument;
                while (stripped instanceof com.sun.source.tree.ParenthesizedTree paren) {
                    stripped = paren.getExpression();
                }
                if (stripped instanceof LambdaExpressionTree || stripped instanceof com.sun.source.tree.MemberReferenceTree) {
                    return false;
                }
                if (stripped == c) {
                    index = i;
                    actual[i] = real;
                } else {
                    actual[i] = trees.getTypeMirror(new TreePath(callPath, argument));
                    if (actual[i] == null || actual[i].getKind() == TypeKind.ERROR) {
                        return false;
                    }
                }
            }
            if (index < 0 || !(trees.getElement(callPath) instanceof ExecutableElement invoked)) {
                return false;
            }
            TypeMirror receiver = null;
            List<ExecutableElement> candidates = new ArrayList<>();
            if (callPath.getLeaf() instanceof MethodInvocationTree call) {
                if (call.getMethodSelect() instanceof MemberSelectTree select) {
                    receiver = trees.getTypeMirror(new TreePath(new TreePath(callPath, select), select.getExpression()));
                }
                for (TypeElement site : callSites(invoked, receiver, callPath)) {
                    for (Element other : elements.getAllMembers(site)) {
                        if (other instanceof ExecutableElement o && o.getKind() == ElementKind.METHOD
                                && o.getSimpleName().equals(invoked.getSimpleName())) {
                            candidates.add(o);
                        }
                    }
                }
            } else if (invoked.getEnclosingElement() instanceof TypeElement owner
                    && owner.getNestingKind() != javax.lang.model.element.NestingKind.ANONYMOUS
                    && owner.getTypeParameters().isEmpty()) {
                for (Element other : owner.getEnclosedElements()) {
                    if (other instanceof ExecutableElement o && o.getKind() == ElementKind.CONSTRUCTOR) {
                        candidates.add(o);
                    }
                }
            } else {
                return false;
            }
            for (ExecutableElement o : candidates) {
                if (o.isVarArgs()) {
                    return false;
                }
                if (o.getParameters().size() != actual.length) {
                    continue;
                }
                if (!o.getTypeParameters().isEmpty()) {
                    return false;
                }
                List<? extends TypeMirror> parameters = parameterTypes(o, receiver);
                boolean[] applies = new boolean[2];
                for (int use = 0; use < 2; use++) {
                    applies[use] = true;
                    for (int i = 0; i < actual.length; i++) {
                        if (containsTypeVariable(parameters.get(i))) {
                            return false;
                        }
                        TypeMirror argument = i == index && use == 1 ? near : actual[i];
                        applies[use] &= types.isAssignable(argument, parameters.get(i));
                    }
                }
                if (applies[0] != applies[1]) {
                    return false;
                }
            }
            return true;
        }

        private List<? extends TypeMirror> parameterTypes(ExecutableElement method, TypeMirror receiver) {
            if (receiver instanceof DeclaredType site && method.getKind() == ElementKind.METHOD) {
                try {
                    return ((ExecutableType) types.asMemberOf(site, method)).getParameterTypes();
                } catch (IllegalArgumentException e) {
                    // not a member of the receiver's type: use the declared types
                }
            }
            return ((ExecutableType) method.asType()).getParameterTypes();
        }

        private boolean containsTypeVariable(TypeMirror type) {
            return switch (type.getKind()) {
                case TYPEVAR -> true;
                case ARRAY -> containsTypeVariable(((javax.lang.model.type.ArrayType) type).getComponentType());
                case WILDCARD -> {
                    WildcardType w = (WildcardType) type;
                    yield w.getExtendsBound() != null && containsTypeVariable(w.getExtendsBound())
                            || w.getSuperBound() != null && containsTypeVariable(w.getSuperBound());
                }
                case DECLARED -> ((DeclaredType) type).getTypeArguments().stream().anyMatch(this::containsTypeVariable);
                default -> false;
            };
        }

        /** The member of the kept type that {@code member} of the real type overrides, or the member itself. */
        private Element inKeptType(Element member, TypeMirror real, DeclaredType site) {
            if (member instanceof ExecutableElement m && types.asElement(real) instanceof TypeElement own
                    && site.asElement() instanceof TypeElement kept) {
                for (Element other : elements.getAllMembers(kept)) {
                    if (other instanceof ExecutableElement o && o.getSimpleName().equals(m.getSimpleName())
                            && elements.overrides(m, o, own)) {
                        return o;
                    }
                }
            }
            return member;
        }

        /** Whether a value of the kept type {@code near} can be stored where a {@code target} is expected. */
        private boolean fits(TypeMirror near, TypeMirror target) {
            if (target == null || target.getKind() == TypeKind.ERROR) {
                return false;
            }
            TypeMirror written = nearest(target, 0);
            return written != null && types.isAssignable(near, written);
        }

        /** Whether the selected member has, seen from the kept type, the type javac gave it for the real one. */
        private boolean isMemberResultSame(TreePath selectPath, MemberSelectTree select, TypeMirror real,
                                           TypeMirror near) {
            Element member = trees.getElement(selectPath);
            if (member == null || member.getModifiers().contains(Modifier.STATIC) || !isReachable(member, real)) {
                return false;
            }
            TreePath resultPath = selectPath;
            if (member instanceof ExecutableElement m) {
                TreePath up = selectPath.getParentPath();
                if (!(up.getLeaf() instanceof MethodInvocationTree call) || call.getMethodSelect() != select
                        || !m.getTypeParameters().isEmpty()) {
                    return false;
                }
                resultPath = up;
            }
            TypeMirror actual = trees.getTypeMirror(resultPath);
            if (actual == null || actual.getKind() == TypeKind.ERROR) {
                return false;
            }
            if (real.getKind() == TypeKind.ARRAY) {
                return actual.getKind() == TypeKind.INT;
            }
            if (!(near instanceof DeclaredType site)) {
                return false;
            }
            try {
                TypeMirror seen = types.asMemberOf(site, inKeptType(member, real, site));
                TypeMirror expected = seen instanceof ExecutableType e ? e.getReturnType() : seen;
                return types.isSameType(expected, actual);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        /**
         * Whether {@code member}, selected from a value of the type {@code receiver} that cannot be written, is also a
         * member of the type that value is kept as.
         */
        private boolean isReachable(Element member, TypeMirror receiver) {
            if (receiver.getKind() == TypeKind.ARRAY) {
                return true;
            }
            SemanticModel.Kept kept = kept(receiver);
            if (kept == null) {
                return false;
            }
            if (kept.cast() != null) {
                return true; // read as the intersection type
            }
            TypeMirror nearest = nearest(receiver, 0);
            if (nearest == null || !(member.getEnclosingElement() instanceof TypeElement owner)) {
                return false;
            }
            if (types.isSubtype(types.erasure(nearest), types.erasure(owner.asType()))) {
                return true;
            }
            if (member instanceof ExecutableElement m && types.asElement(receiver) instanceof TypeElement site
                    && types.asElement(nearest) instanceof TypeElement kept2) {
                for (Element other : elements.getAllMembers(kept2)) {
                    if (other instanceof ExecutableElement o && o.getSimpleName().equals(m.getSimpleName())
                            && elements.overrides(m, o, site)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** Whether the class, and each class that encloses it, can be named in the async method. */
        private boolean isAccessible(TypeElement type) {
            if (scope == null) {
                return true;
            }
            return accessible.computeIfAbsent(type, t -> {
                for (Element e = t; e instanceof TypeElement c; e = e.getEnclosingElement()) {
                    if (!trees.isAccessible(scope, c)) {
                        return false;
                    }
                }
                return true;
            });
        }

        private static boolean isConstant(Element element) {
            return element instanceof VariableElement v && v.getConstantValue() != null;
        }

        private static boolean isTypeOrPackage(Element element) {
            return element != null && (element.getKind().isClass() || element.getKind().isInterface()
                    || element.getKind() == ElementKind.PACKAGE);
        }

        /** The derived offset of a variable's name: after its type, skipping modifiers and comments. */
        private int findName(VariableTree variable) {
            String name = variable.getName().toString();
            long start = positions.getStartPosition(cu, variable);
            long typeEnd = variable.getType() == null ? -1 : positions.getEndPosition(cu, variable.getType());
            long end = positions.getEndPosition(cu, variable);
            int limit = end > 0 ? (int) Math.min(end, derived.length()) : derived.length();
            int found = findName(name, (int) (typeEnd >= 0 && typeEnd >= start ? typeEnd : start), limit);
            // With brackets after the name (int x[]) the type ends after the name: search from the start.
            return found >= 0 || start < 0 ? found : findName(name, (int) start, limit);
        }

        private int findName(String name, int from, int limit) {
            int i = from;
            while (i >= 0 && i < limit) {
                char c = derived.charAt(i);
                if (derived.startsWith("//", i)) {
                    int eol = derived.indexOf('\n', i);
                    i = eol < 0 ? limit : eol + 1;
                } else if (derived.startsWith("/*", i)) {
                    int close = derived.indexOf("*/", i + 2);
                    i = close < 0 ? limit : close + 2;
                } else if (Character.isJavaIdentifierStart(c)) {
                    int j = i;
                    while (j < limit && Character.isJavaIdentifierPart(derived.charAt(j))) {
                        j++;
                    }
                    if (derived.substring(i, j).equals(name) && (i == 0 || derived.charAt(i - 1) != '@')) {
                        return i;
                    }
                    i = j;
                } else {
                    i++;
                }
            }
            return -1;
        }

        private long range(Tree tree) {
            int start = map.toOriginal((int) positions.getStartPosition(cu, tree));
            int end = map.toOriginal((int) positions.getEndPosition(cu, tree));
            return SemanticModel.range(start, end);
        }

        private int original(Tree tree) {
            return map.toOriginal((int) positions.getStartPosition(cu, tree));
        }
    }

    private static final class Source extends SimpleJavaFileObject {
        private final String text;

        Source(String path, String text) {
            super(URI.create("mem:///" + path), Kind.SOURCE);
            this.text = text;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return text;
        }
    }
}

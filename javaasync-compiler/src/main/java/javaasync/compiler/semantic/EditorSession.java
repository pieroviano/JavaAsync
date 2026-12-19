package javaasync.compiler.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Scope;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.analysis.AsyncMethod;
import javaasync.compiler.ide.AwaitInfo;
import javaasync.compiler.ide.Completions;
import javaasync.compiler.ide.DocSymbol;
import javaasync.compiler.ide.ElementInfo;
import javaasync.compiler.ide.Location;
import javaasync.compiler.ide.MethodInfo;
import javaasync.compiler.ide.Problem;
import javaasync.compiler.ide.Range;
import javaasync.compiler.ide.Reference;
import javaasync.compiler.ide.ScopeInfo;
import javaasync.compiler.ide.SemanticToken;
import javaasync.compiler.ide.Signatures;
import javaasync.compiler.ide.TypeInfo;
import javaasync.compiler.parse.ParsedUnit;
import org.antlr.v4.runtime.Token;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;

/**
 * An analysis of the desugared view of files that may contain errors, for editing features. It keeps the javac task
 * alive, so that a position of the original source can be mapped to the desugared view, asked about (element, type,
 * scope) and mapped back.
 *
 * <p>Unlike {@link JavacAttribution}, javac reports all errors (it analyzes after errors, too); methods that have
 * syntax errors are replaced in the view by a stub, so that they do not disturb the rest of the file. Nothing here
 * throws on incomplete input: if javac fails, {@link #failure()} says why and the queries answer "nothing".
 *
 * <p>Not thread-safe, and neither is the file manager it was given: callers serialize all use.
 */
public final class EditorSession {

    /**
     * One file.
     *
     * @param id      what the caller calls the file, e.g. its URI; returned in locations
     * @param methods the async methods that were found, without the nested ones
     * @param blanked the methods of {@code methods} that have errors and are replaced by a stub in the view
     * @param stubs   bodies of other methods that are replaced by a stub too, to analyze less (they must not overlap
     *                the async methods)
     */
    public record Unit(String id, ParsedUnit parsed, String outputPath, List<AsyncMethod> methods,
                       Set<AsyncMethod> blanked, List<Range> stubs) {

        public Unit(String id, ParsedUnit parsed, String outputPath, List<AsyncMethod> methods,
                    Set<AsyncMethod> blanked) {
            this(id, parsed, outputPath, methods, blanked, List.of());
        }
    }

    private static final Set<ElementKind> LOCALS = Set.of(ElementKind.PARAMETER, ElementKind.LOCAL_VARIABLE,
            ElementKind.EXCEPTION_PARAMETER, ElementKind.RESOURCE_VARIABLE, ElementKind.BINDING_VARIABLE);
    private static final Set<ElementKind> MEMBER_KINDS = Set.of(ElementKind.FIELD, ElementKind.METHOD,
            ElementKind.ENUM_CONSTANT, ElementKind.CLASS, ElementKind.INTERFACE, ElementKind.ENUM,
            ElementKind.RECORD, ElementKind.ANNOTATION_TYPE);
    private static final Set<String> TYPE_KEYWORDS = Set.of("class", "interface", "enum", "record");

    /** A file as javac sees it. */
    private static final class View {
        final Unit unit;
        final OffsetMap map;
        final String derived;
        CompilationUnitTree cu;

        View(Unit unit, OffsetMap map, String derived) {
            this.unit = unit;
            this.map = map;
            this.derived = derived;
        }
    }

    private final Map<Unit, View> views = new IdentityHashMap<>();
    private final Map<URI, View> viewsBySource = new HashMap<>();
    private final Map<Unit, List<Problem>> problems = new IdentityHashMap<>();
    private Throwable failure;
    private Trees trees;
    private Elements elements;
    private Types types;
    private SourcePositions positions;
    private boolean analyzed;

    private EditorSession() {
    }

    /**
     * Analyzes the units together.
     *
     * @param files a file manager with the class path set, see {@link JavacAttribution#newFileManager}
     */
    public static EditorSession analyze(List<Unit> units, StandardJavaFileManager files) {
        EditorSession session = new EditorSession();
        try {
            session.run(units, files);
        } catch (IOException | RuntimeException | AssertionError | StackOverflowError e) {
            session.failure = e;
            session.analyzed = false;
        }
        return session;
    }

    /** Why the analysis failed, if it did: a bug in JavaAsync, or in javac on unexpected input. */
    public Optional<Throwable> failure() {
        return Optional.ofNullable(failure);
    }

    /** The errors that javac reports for the unit, at their positions in the original source. */
    public List<Problem> problems(Unit unit) {
        return problems.getOrDefault(unit, List.of());
    }

    private void run(List<Unit> units, StandardJavaFileManager files) throws IOException {
        run(units, files, Desugarer.HELPER_SOURCE);
        boolean lambdas = units.stream().anyMatch(u -> u.methods().stream().anyMatch(AsyncMethod::isLambda));
        int before = problems.values().stream().mapToInt(List::size).sum();
        if (lambdas && before > 0) {
            // As in JavacAttribution: the helper for lambdas that are empty streams only if the plain one has errors.
            reset();
            run(units, files, Desugarer.HELPER_SOURCE_STREAMS);
            if (problems.values().stream().mapToInt(List::size).sum() > before) {
                reset();
                run(units, files, Desugarer.HELPER_SOURCE);
            }
        }
    }

    private void reset() {
        views.clear();
        viewsBySource.clear();
        problems.clear();
    }

    private void run(List<Unit> units, StandardJavaFileManager files, String helper) throws IOException {
        javax.tools.JavaCompiler javac = JavacAttribution.systemCompiler();
        List<JavaFileObject> sources = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            OffsetMap map = Desugarer.desugar(u.parsed(), u.methods(), u.blanked(), u.stubs());
            View view = new View(u, map, map.apply());
            // A directory per unit: two files may declare the same class, and javac then reports it.
            JavaFileObject file = new Source("u" + i + "/" + u.outputPath(), view.derived);
            views.put(u, view);
            viewsBySource.put(file.toUri(), view);
            sources.add(file);
        }
        sources.add(new Source(Desugarer.HELPER_PATH, helper));

        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        // Attribute after errors: the editor wants every attribution error and type it can get. Flow analysis is not run
        // after errors: javac 17 fails an assertion on the trees of erroneous code there.
        JavacTask task = (JavacTask) javac.getTask(null, files, collector,
                List.of("-proc:none", "-implicit:none", "-Xlint:none", "-XDshould-stop.ifError=ATTR"), null,
                sources);
        Iterable<? extends CompilationUnitTree> parsed = task.parse();
        int syntactic = collector.getDiagnostics().size();
        for (CompilationUnitTree cu : parsed) {
            View v = viewsBySource.get(cu.getSourceFile().toUri());
            if (v != null) {
                v.cu = cu;
            }
        }
        task.analyze();
        trees = Trees.instance(task);
        elements = task.getElements();
        types = task.getTypes();
        positions = trees.getSourcePositions();
        analyzed = true;

        Map<Unit, Set<String>> seen = new IdentityHashMap<>();
        List<? extends javax.tools.Diagnostic<? extends JavaFileObject>> all = collector.getDiagnostics();
        for (int i = 0; i < all.size(); i++) {
            javax.tools.Diagnostic<? extends JavaFileObject> d = all.get(i);
            if (d.getKind() != javax.tools.Diagnostic.Kind.ERROR || d.getSource() == null) {
                continue;
            }
            View v = viewsBySource.get(d.getSource().toUri());
            if (v == null) {
                continue;
            }
            // The parser of JavaAsync has reported the syntax errors already, in its own words.
            if (i < syntactic && !v.unit.parsed().syntaxErrors().isEmpty()) {
                continue;
            }
            Problem p = toProblem(d, v);
            if (seen.computeIfAbsent(v.unit, k -> new HashSet<>()).add(p.range() + p.diagnostic().message())) {
                problems.computeIfAbsent(v.unit, k -> new ArrayList<>()).add(p);
            }
        }
        for (View v : views.values()) {
            checkLambdaTargets(v);
        }
    }

    /**
     * A target type that javac accepts but an async lambda cannot have, such as {@code Supplier<Object>}, is
     * reported as the compiler reports it. A lambda that has other problems is left alone.
     */
    private void checkLambdaTargets(View v) {
        if (v.cu == null) {
            return;
        }
        Map<Integer, AsyncMethod> lambdas = new HashMap<>();
        for (AsyncMethod m : v.unit.methods()) {
            int start = m.parameters().getStart().getStartIndex();
            boolean stubbed = v.unit.stubs().stream().anyMatch(r -> start >= r.start() && start < r.end());
            if (m.isLambda() && !v.unit.blanked().contains(m) && !stubbed
                    && !Desugarer.insideBlanked(m, v.unit.methods(), v.unit.blanked())) {
                lambdas.put(v.map.toDerived(start), m);
            }
        }
        if (lambdas.isEmpty()) {
            return;
        }
        List<Problem> found = new ArrayList<>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitLambdaExpression(LambdaExpressionTree lambda, Void unused) {
                AsyncMethod m = lambdas.get((int) positions.getStartPosition(v.cu, lambda));
                if (m != null) {
                    TreePath path = new TreePath(getCurrentPath(), lambda);
                    int from = m.declaration().getStart().getStartIndex();
                    int to = m.declaration().getStop().getStopIndex() + 1;
                    boolean hasProblem = problems(v.unit).stream()
                            .anyMatch(p -> p.range().start() < to && p.range().end() > from);
                    if (trees.getTypeMirror(path) != null && trees.getTypeMirror(path).getKind() == TypeKind.DECLARED) {
                        var target = JavacAttribution.lambdaTarget(trees, types, elements, path);
                        Token at = m.name();
                        String file = v.unit.parsed().source().name();
                        Range atName = new Range(at.getStartIndex(), at.getStopIndex() + 1);
                        if (m.stream() && (target.problem() != null || !target.stream())) {
                            // With 'yield return' the target must return a Flow.Publisher: javac's error is about the
                            // Publisher that the view of the lambda returns, at the opening brace of its body.
                            int open = m.bodyStart().getStartIndex();
                            problems.getOrDefault(v.unit, new ArrayList<>()).removeIf(
                                    p -> p.range().start() == open && p.diagnostic().code() == DiagnosticCode.JAVA);
                            found.add(new Problem(Diagnostic.error(DiagnosticCode.ASYNC_LAMBDA_TARGET, file,
                                    at.getLine(), at.getCharPositionInLine() + 1,
                                    JavacAttribution.STREAM_TARGET_MESSAGE), atName));
                        } else if (!hasProblem && target.problem() != null) {
                            found.add(new Problem(Diagnostic.error(DiagnosticCode.ASYNC_LAMBDA_TARGET, file,
                                    at.getLine(), at.getCharPositionInLine() + 1, target.problem()), atName));
                        } else if (target.problem() == null && target.stream() && !m.stream()) {
                            streamValueProblems(v, m, found);
                        }
                        if (m.cancellable() && target.problem() == null && target.stream()) {
                            found.add(new Problem(Diagnostic.error(DiagnosticCode.CANCELLABLE_ON_STREAM, file,
                                    at.getLine(), at.getCharPositionInLine() + 1,
                                    JavacAttribution.STREAM_CANCELLABLE_MESSAGE), atName));
                        }
                    }
                }
                return super.visitLambdaExpression(lambda, unused);
            }
        }.scan(v.cu, null);
        if (!found.isEmpty()) {
            problems.computeIfAbsent(v.unit, k -> new ArrayList<>()).addAll(found);
        }
    }

    /**
     * A lambda without {@code yield return} whose target returns a {@code Flow.Publisher} is an empty stream: an
     * expression body, or a {@code return} with a value, is an error, in place of javac's message about the future
     * that the view of the lambda returns.
     */
    private void streamValueProblems(View v, AsyncMethod m, List<Problem> found) {
        String file = v.unit.parsed().source().name();
        List<int[]> ranges = new ArrayList<>();
        if (m.expressionBody() != null) {
            Token at = m.name();
            found.add(new Problem(Diagnostic.error(DiagnosticCode.EXPRESSION_BODY_STREAM, file, at.getLine(),
                    at.getCharPositionInLine() + 1, JavacAttribution.STREAM_EXPRESSION_MESSAGE),
                    new Range(at.getStartIndex(), at.getStopIndex() + 1)));
            ranges.add(new int[] {m.expressionBody().getStart().getStartIndex(),
                    m.expressionBody().getStop().getStopIndex() + 1});
        }
        for (var r : m.returns()) {
            if (!r.expression().isEmpty()) {
                Token at = r.RETURN().getSymbol();
                found.add(new Problem(Diagnostic.error(DiagnosticCode.RETURN_VALUE_IN_VOID_ASYNC, file, at.getLine(),
                        at.getCharPositionInLine() + 1, JavacAttribution.STREAM_RETURN_MESSAGE),
                        new Range(at.getStartIndex(), at.getStopIndex() + 1)));
                ranges.add(new int[] {r.getStart().getStartIndex(), r.getStop().getStopIndex() + 1});
            }
        }
        problems.getOrDefault(v.unit, new ArrayList<>()).removeIf(p -> p.diagnostic().code() == DiagnosticCode.JAVA
                && ranges.stream().anyMatch(r -> p.range().start() >= r[0] && p.range().start() < r[1]));
    }

    private static Problem toProblem(javax.tools.Diagnostic<? extends JavaFileObject> d, View v) {
        String text = v.unit.parsed().source().text();
        String message = "javac: " + d.getMessage(Locale.ROOT);
        long position = d.getPosition() == javax.tools.Diagnostic.NOPOS ? 0 : d.getPosition();
        long startPosition = d.getStartPosition() == javax.tools.Diagnostic.NOPOS ? position : d.getStartPosition();
        long endPosition = d.getEndPosition() == javax.tools.Diagnostic.NOPOS ? startPosition + 1 : d.getEndPosition();
        int start = Math.min(v.map.toOriginal((int) startPosition), text.length());
        int end = Math.min(Math.max(v.map.toOriginal((int) endPosition), start + 1), text.length());
        end = Math.max(end, start);
        for (AsyncMethod m : v.unit.methods()) {
            if (!v.unit.blanked().contains(m)) {
                for (var await : m.awaits()) {
                    if (await.AWAIT().getSymbol().getStartIndex() == start) {
                        // An error in the call that stands for 'await': it is about the whole expression.
                        var on = javaasync.grammar.JavaAsyncParserBase.onClauseOf(await);
                        end = Math.min((on != null ? on : await).getStop().getStopIndex() + 1, text.length());
                    }
                }
            }
        }
        // The diagnostic points at its preferred position, which is not always at the start of its range.
        int at = Math.min(Math.max(v.map.toOriginal((int) position), start), end);
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < at; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        boolean notPublisher = message.contains(Desugarer.NOT_A_PUBLISHER);
        Diagnostic diagnostic = Diagnostic.error(notPublisher ? DiagnosticCode.FOR_AWAIT_SOURCE : DiagnosticCode.JAVA,
                v.unit.parsed().source().name(), line, at - lineStart + 1,
                notPublisher ? Desugarer.FOR_AWAIT_MESSAGE : message);
        return new Problem(diagnostic, new Range(start, end));
    }

    // ---------------------------------------------------------------------------------------------------------
    // Positions

    /** The declaration that the name at {@code offset} refers to or declares. */
    public Optional<ElementInfo> elementAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null) {
            return Optional.empty();
        }
        if (inStub(v, offset)) {
            return Optional.empty();
        }
        Hit hit = hitAt(v, derivedOffset(v, offset));
        if (hit == null) {
            return Optional.empty();
        }
        Element element = hit.element();
        TypeElement owner = enclosingType(element);
        TypeElement top = owner;
        while (top != null && outerType(top) != null) {
            top = outerType(top);
        }
        return Optional.of(new ElementInfo(simpleName(element), element.getKind(), describe(element),
                elementType(element), originalRange(v, hit.name()[0], hit.name()[1]), declaration(element),
                Optional.ofNullable(docOf(element)),
                LOCALS.contains(element.getKind()) || owner == null ? Optional.empty()
                        : Optional.of(owner.getQualifiedName().toString()),
                LOCALS.contains(element.getKind()) || top == null ? Optional.empty()
                        : Optional.of(top.getQualifiedName().toString()),
                element instanceof ExecutableElement x ? x.getParameters().size() : -1));
    }

    private record Hit(Element element, int[] name) {
    }

    /** The element named at the derived offset. */
    private Hit hitAt(View v, int derived) {
        for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
            int[] name = nameRange(v, p.getLeaf());
            if (name == null || derived < name[0] || derived >= name[1]) {
                continue;
            }
            Element element = trees.getElement(p);
            if (element == null || isHelper(element)) {
                continue;
            }
            return new Hit(element, name);
        }
        return null;
    }

    private static TypeElement enclosingType(Element element) {
        for (Element e = element; e != null; e = e.getEnclosingElement()) {
            if (e instanceof TypeElement t) {
                return t;
            }
        }
        return null;
    }

    private String docOf(Element element) {
        try {
            String doc = elements.getDocComment(element);
            return doc == null || doc.isBlank() ? null : doc.strip();
        } catch (RuntimeException | AssertionError e) {
            return null;
        }
    }

    /** The type of the expression at {@code offset}: the innermost one that contains it. */
    public Optional<TypeInfo> typeAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null) {
            return Optional.empty();
        }
        if (inStub(v, offset)) {
            return Optional.empty();
        }
        int derived = derivedOffset(v, offset);
        for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
            Tree leaf = p.getLeaf();
            if (!(leaf instanceof ExpressionTree) && !(leaf instanceof VariableTree)) {
                continue;
            }
            boolean methodName = isMethodName(p);
            if (!methodName && isHelperName(p)) {
                continue; // part of what stands in for 'await': the expression around it is what the user wrote
            }
            TreePath typed = methodName ? p.getParentPath() : p; // "f" in "f(x)" has the type of the call
            TypeMirror type = trees.getTypeMirror(typed);
            if (type == null || type.getKind() == TypeKind.ERROR || type.getKind() == TypeKind.PACKAGE
                    || type.getKind() == TypeKind.NONE) {
                continue;
            }
            Tree tree = typed.getLeaf();
            long start = positions.getStartPosition(v.cu, tree);
            long end = positions.getEndPosition(v.cu, tree);
            if (start < 0 || end <= start) {
                continue;
            }
            int[] name = nameRange(v, tree);
            if (name != null && tree instanceof VariableTree) {
                start = name[0];
                end = name[1];
            }
            return Optional.of(new TypeInfo(type.toString(), originalRange(v, (int) start, (int) end)));
        }
        return Optional.empty();
    }

    /** The names visible at {@code offset}. */
    public Optional<ScopeInfo> scopeAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null) {
            return Optional.empty();
        }
        if (inStub(v, offset)) {
            return Optional.empty();
        }
        int derived = derivedOffset(v, offset);
        for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
            Scope scope;
            try {
                scope = trees.getScope(p);
            } catch (RuntimeException | AssertionError e) {
                continue; // javac cannot build an environment for every kind of tree
            }
            if (scope != null) {
                return Optional.of(describe(scope));
            }
        }
        return Optional.empty();
    }

    private View view(Unit unit) {
        View v = views.get(unit);
        return analyzed && v != null && v.cu != null ? v : null;
    }

    /** True inside a body that the view replaces by a stub: nothing there describes what the user wrote. */
    private static boolean inStub(View v, int offset) {
        for (AsyncMethod m : v.unit.methods()) {
            if (v.unit.blanked().contains(m) && m.hasBody()
                    && offset >= m.body().getStart().getStartIndex() && offset <= m.body().getStop().getStopIndex()) {
                return true;
            }
        }
        return false;
    }

    private static int derivedOffset(View v, int originalOffset) {
        int clamped = Math.max(0, Math.min(originalOffset, v.unit.parsed().source().text().length()));
        return Math.min(v.map.toDerived(clamped), v.derived.length());
    }

    /** The range in the original text of the derived range; never empty unless the text is. */
    private static Range originalRange(View v, int derivedStart, int derivedEnd) {
        int length = v.unit.parsed().source().text().length();
        int start = Math.min(v.map.toOriginal(derivedStart), length);
        int end = Math.min(Math.max(v.map.toOriginal(derivedEnd), start + 1), length);
        return new Range(start, Math.max(start, end));
    }

    /** The innermost tree that contains {@code offset}. */
    private TreePath pathAt(View v, int derived) {
        TreePath[] best = {new TreePath(v.cu)};
        new TreePathScanner<Void, Void>() {
            @Override
            public Void scan(Tree tree, Void unused) {
                if (tree == null) {
                    return null;
                }
                long start = positions.getStartPosition(v.cu, tree);
                long end = positions.getEndPosition(v.cu, tree);
                boolean known = start >= 0 && end > start;
                if (known && !(start <= derived && derived < end)) {
                    return null;
                }
                if (known) {
                    best[0] = new TreePath(getCurrentPath(), tree);
                }
                return super.scan(tree, unused);
            }
        }.scan(new TreePath(v.cu), null);
        return best[0];
    }

    /**
     * The derived range of the name that {@code tree} refers to or declares, or null if it has no name of its own:
     * only a name can be asked about, not the expression around it.
     */
    private int[] nameRange(View v, Tree tree) {
        long start = positions.getStartPosition(v.cu, tree);
        long end = positions.getEndPosition(v.cu, tree);
        if (start < 0 || end <= start) {
            return null;
        }
        String derived = v.derived;
        switch (tree.getKind()) {
            case IDENTIFIER:
                return new int[] {(int) start, (int) end};
            case MEMBER_SELECT: {
                String name = ((MemberSelectTree) tree).getIdentifier().toString();
                return endsWithName(derived, (int) start, (int) end, name);
            }
            case MEMBER_REFERENCE: {
                String name = ((MemberReferenceTree) tree).getName().toString();
                return endsWithName(derived, (int) start, (int) end, name);
            }
            case VARIABLE: {
                VariableTree variable = (VariableTree) tree;
                long typeEnd = variable.getType() == null ? -1 : positions.getEndPosition(v.cu, variable.getType());
                int from = (int) (typeEnd >= start ? typeEnd : start);
                int at = findIdentifier(derived, from, (int) end, variable.getName().toString(), false, false);
                return at < 0 ? null : new int[] {at, at + variable.getName().length()};
            }
            case METHOD: {
                MethodTree method = (MethodTree) tree;
                String name = method.getName().toString();
                int from = (int) start;
                if (method.getReturnType() != null) {
                    long returnEnd = positions.getEndPosition(v.cu, method.getReturnType());
                    from = returnEnd >= start ? (int) returnEnd : from;
                } else {
                    name = enclosingClassName(v, tree, name);
                }
                int at = findIdentifier(derived, from, (int) end, name, false, true);
                return at < 0 ? null : new int[] {at, at + name.length()};
            }
            case CLASS, INTERFACE, ENUM, RECORD, ANNOTATION_TYPE: {
                String name = ((ClassTree) tree).getSimpleName().toString();
                if (name.isEmpty()) {
                    return null; // anonymous
                }
                int at = findIdentifier(derived, (int) start, (int) end, name, true, false);
                return at < 0 ? null : new int[] {at, at + name.length()};
            }
            default:
                return null;
        }
    }

    /** A constructor is named after its class. */
    private String enclosingClassName(View v, Tree constructor, String name) {
        if (!name.equals("<init>")) {
            return name;
        }
        class Finder extends TreePathScanner<Void, Void> {
            String found = name;

            @Override
            public Void visitClass(ClassTree c, Void unused) {
                if (c.getMembers().contains(constructor)) {
                    found = c.getSimpleName().toString();
                }
                return super.visitClass(c, unused);
            }
        }
        Finder finder = new Finder();
        finder.scan(new TreePath(v.cu), null);
        return finder.found;
    }

    private static int[] endsWithName(String text, int start, int end, String name) {
        int at = end - name.length();
        return at >= start && text.startsWith(name, at) ? new int[] {at, end} : null;
    }

    /**
     * The first identifier {@code name} in {@code [from, to)}, skipping comments, string and character literals.
     *
     * @param afterTypeKeyword only after {@code class}, {@code interface}, {@code enum} or {@code record}
     * @param beforeParen      only if followed by {@code (}
     */
    private static int findIdentifier(String text, int from, int to, String name, boolean afterTypeKeyword,
                                      boolean beforeParen) {
        int limit = Math.min(to, text.length());
        boolean keywordSeen = !afterTypeKeyword;
        int i = Math.max(from, 0);
        while (i < limit) {
            char c = text.charAt(i);
            if (text.startsWith("//", i)) {
                int eol = text.indexOf('\n', i);
                i = eol < 0 ? limit : eol + 1;
            } else if (text.startsWith("/*", i)) {
                int close = text.indexOf("*/", i + 2);
                i = close < 0 ? limit : close + 2;
            } else if (c == '"' || c == '\'') {
                i++;
                while (i < limit && text.charAt(i) != c) {
                    i += text.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
            } else if (Character.isJavaIdentifierStart(c)) {
                int j = i;
                while (j < limit && Character.isJavaIdentifierPart(text.charAt(j))) {
                    j++;
                }
                String word = text.substring(i, j);
                if (!keywordSeen) {
                    keywordSeen = TYPE_KEYWORDS.contains(word);
                } else if (word.equals(name) && (i == 0 || text.charAt(i - 1) != '@') && (!beforeParen
                        || nextSignificant(text, j, limit) == '(')) {
                    return i;
                }
                i = j;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static char nextSignificant(String text, int from, int limit) {
        for (int i = from; i < limit; i++) {
            if (!Character.isWhitespace(text.charAt(i))) {
                return text.charAt(i);
            }
        }
        return '\0';
    }

    private boolean isHelperName(TreePath path) {
        Tree leaf = path.getLeaf();
        if (!(leaf instanceof IdentifierTree) && !(leaf instanceof MemberSelectTree)) {
            return false;
        }
        Element element = trees.getElement(path);
        return element != null && isHelper(element);
    }

    private boolean isMethodName(TreePath path) {
        Tree leaf = path.getLeaf();
        TreePath parent = path.getParentPath();
        return parent != null && parent.getLeaf() instanceof MethodInvocationTree call
                && call.getMethodSelect() == leaf;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Editing support: await, references, outline, tokens, completion, signatures

    /** The name that the workspace puts at the cursor of a document to make it parse; see {@link #completionsAt}. */
    public static final String CURSOR = "__jacursor__";

    private static final List<String> STATEMENT_KEYWORDS = List.of("if", "else", "for", "while", "do", "switch",
            "case", "default", "break", "continue", "return", "throw", "try", "catch", "finally", "new", "this",
            "super", "null", "true", "false", "instanceof", "var", "final", "int", "long", "double", "float",
            "boolean", "char", "byte", "short", "void", "synchronized", "assert", "yield");
    private static final List<String> MEMBER_KEYWORDS = List.of("public", "protected", "private", "static", "final",
            "abstract", "synchronized", "native", "transient", "volatile", "default", "class", "interface", "enum",
            "record", "extends", "implements", "throws", "int", "long", "double", "float", "boolean", "char", "byte",
            "short", "void");
    private static final List<String> TOP_LEVEL_KEYWORDS = List.of("package", "import", "public", "final",
            "abstract", "class", "interface", "enum", "record");

    /** The {@code await} expression whose keyword contains {@code offset}. */
    public Optional<AwaitInfo> awaitAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null) {
            return Optional.empty();
        }
        for (AsyncMethod m : v.unit.methods()) {
            if (v.unit.blanked().contains(m)) {
                continue;
            }
            for (var a : m.awaits()) {
                var t = a.AWAIT().getSymbol();
                var onClause = javaasync.grammar.JavaAsyncParserBase.onClauseOf(a);
                boolean atOn = onClause != null && offset >= onClause.ON().getSymbol().getStartIndex()
                        && offset <= onClause.ON().getSymbol().getStopIndex() + 1;
                if (!atOn && (offset < t.getStartIndex() || offset > t.getStopIndex() + 1)) {
                    continue;
                }
                int derived = v.map.toDerived(t.getStartIndex());
                for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
                    if (p.getLeaf() instanceof MethodInvocationTree call && !call.getArguments().isEmpty()
                            && isHelperName(new TreePath(p, call.getMethodSelect()))) {
                        TypeMirror operand = trees.getTypeMirror(new TreePath(p, call.getArguments().get(0)));
                        TypeMirror result = trees.getTypeMirror(p);
                        if (operand == null || result == null || operand.getKind() == TypeKind.ERROR) {
                            return Optional.empty();
                        }
                        return Optional.of(new AwaitInfo(new Range(t.getStartIndex(), t.getStopIndex() + 1),
                                operand.toString(), result.toString()));
                    }
                }
            }
            for (var loop : m.awaitLoops()) {
                var t = loop.AWAIT().getSymbol();
                if (offset < t.getStartIndex() || offset > t.getStopIndex() + 1) {
                    continue;
                }
                // The source is the argument of the call that stands for the loop's await: it ends with "each(".
                int derived = v.map.toDerived(loop.expression().getStart().getStartIndex()) - 1;
                for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
                    if (p.getLeaf() instanceof MethodInvocationTree call && call.getArguments().size() == 1
                            && isHelperName(new TreePath(p, call.getMethodSelect()))) {
                        TypeMirror operand = trees.getTypeMirror(new TreePath(p, call.getArguments().get(0)));
                        TypeMirror result = trees.getTypeMirror(p);
                        if (operand == null || result == null || operand.getKind() == TypeKind.ERROR
                                || !(result instanceof DeclaredType iterable)
                                || iterable.getTypeArguments().size() != 1) {
                            return Optional.empty();
                        }
                        TypeMirror element = iterable.getTypeArguments().get(0);
                        if (element instanceof TypeVariable capture && capture.toString().startsWith("capture")) {
                            element = capture.getUpperBound();
                        }
                        return Optional.of(new AwaitInfo(new Range(t.getStartIndex(), t.getStopIndex() + 1),
                                operand.toString(), element.toString()));
                    }
                }
            }
        }
        return Optional.empty();
    }

    /** The method that contains {@code offset}, if any. */
    public Optional<MethodInfo> methodAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null) {
            return Optional.empty();
        }
        boolean bodyAsync = inAsyncBody(v, offset);
        for (TreePath p = pathAt(v, derivedOffset(v, offset)); p != null; p = p.getParentPath()) {
            if (!(p.getLeaf() instanceof MethodTree m)) {
                continue;
            }
            long start = positions.getStartPosition(v.cu, m);
            long end = positions.getEndPosition(v.cu, m);
            if (start < 0 || end <= start) {
                continue;
            }
            Range declaration = originalRange(v, (int) start, (int) end);
            Optional<Range> returnType = Optional.empty();
            if (m.getReturnType() != null) {
                long rs = positions.getStartPosition(v.cu, m.getReturnType());
                long re = positions.getEndPosition(v.cu, m.getReturnType());
                if (rs >= 0 && re > rs) {
                    returnType = Optional.of(originalRange(v, (int) rs, (int) re));
                }
            }
            boolean async = false;
            int[] name = nameRange(v, m);
            if (name != null) {
                int nameStart = originalRange(v, name[0], name[1]).start();
                for (AsyncMethod am : v.unit.methods()) {
                    if (am.name().getStartIndex() == nameStart && am.declaration().getStop() != null) {
                        async = true;
                        declaration = new Range(am.declaration().getStart().getStartIndex(),
                                am.declaration().getStop().getStopIndex() + 1);
                    }
                }
            }
            String methodName = m.getName().toString().equals("<init>") ? enclosingClassName(v, m, "<init>")
                    : m.getName().toString();
            return Optional.of(new MethodInfo(methodName, declaration, returnType, async, declaration.start(),
                    bodyAsync));
        }
        return Optional.empty();
    }

    /** Calls {@link #name} for every tree that is a name of an element, with the derived range of the name. */
    private abstract class NameScanner extends TreePathScanner<Void, Void> {
        final View v;

        NameScanner(View v) {
            this.v = v;
        }

        abstract void name(TreePath path, int[] derivedName);

        private void check() {
            TreePath path = getCurrentPath();
            int[] name = nameRange(v, path.getLeaf());
            if (name != null && !v.map.isGenerated(name[0])) {
                name(path, name);
            }
        }

        @Override
        public Void visitIdentifier(IdentifierTree node, Void unused) {
            check();
            return super.visitIdentifier(node, unused);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree node, Void unused) {
            check();
            return super.visitMemberSelect(node, unused);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree node, Void unused) {
            check();
            return super.visitMemberReference(node, unused);
        }

        @Override
        public Void visitVariable(VariableTree node, Void unused) {
            check();
            return super.visitVariable(node, unused);
        }

        @Override
        public Void visitMethod(MethodTree node, Void unused) {
            check();
            return super.visitMethod(node, unused);
        }

        @Override
        public Void visitClass(ClassTree node, Void unused) {
            check();
            return super.visitClass(node, unused);
        }
    }

    /** The declaration and all uses in this document of the element named at {@code offset}. */
    public Optional<List<Reference>> referencesAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null || inStub(v, offset)) {
            return Optional.empty();
        }
        Hit hit = hitAt(v, derivedOffset(v, offset));
        if (hit == null) {
            return Optional.empty();
        }
        Element target = hit.element();
        List<Reference> found = new ArrayList<>();
        Set<Range> seen = new HashSet<>();
        new NameScanner(v) {
            @Override
            void name(TreePath path, int[] derivedName) {
                Element e = trees.getElement(path);
                if (e == null || !e.equals(target) || isHelper(e)) {
                    return;
                }
                Range r = originalRange(v, derivedName[0], derivedName[1]);
                if (seen.add(r)) {
                    Tree leaf = path.getLeaf();
                    found.add(new Reference(r, leaf instanceof VariableTree || leaf instanceof MethodTree
                            || leaf instanceof ClassTree));
                }
            }
        }.scan(new TreePath(v.cu), null);
        found.sort(java.util.Comparator.comparingInt(r -> r.range().start()));
        return Optional.of(found);
    }

    /** The kind of the element named at {@code offset}, for deciding whether it can be renamed. */
    public Optional<ElementKind> kindAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null || inStub(v, offset)) {
            return Optional.empty();
        }
        Hit hit = hitAt(v, derivedOffset(v, offset));
        return hit == null ? Optional.empty() : Optional.of(hit.element().getKind());
    }

    /** The declarations of the document, nested as in the source. */
    public List<DocSymbol> symbols(Unit unit) {
        View v = view(unit);
        if (v == null) {
            return List.of();
        }
        List<DocSymbol> result = new ArrayList<>();
        for (Tree t : v.cu.getTypeDecls()) {
            symbol(v, new TreePath(new TreePath(v.cu), t), result);
        }
        return result;
    }

    private void symbol(View v, TreePath path, List<DocSymbol> out) {
        Tree tree = path.getLeaf();
        if (!(tree instanceof ClassTree) && !(tree instanceof MethodTree) && !(tree instanceof VariableTree)) {
            return;
        }
        int[] name = nameRange(v, tree);
        long start = positions.getStartPosition(v.cu, tree);
        long end = positions.getEndPosition(v.cu, tree);
        Element element = trees.getElement(path);
        if (name == null || start < 0 || end <= start || element == null || isHelper(element)) {
            return;
        }
        Range selection = originalRange(v, name[0], name[1]);
        Range range = originalRange(v, (int) start, (int) end);
        for (AsyncMethod am : v.unit.methods()) {
            if (am.name().getStartIndex() == selection.start() && am.declaration().getStop() != null) {
                range = new Range(am.declaration().getStart().getStartIndex(),
                        am.declaration().getStop().getStopIndex() + 1);
            }
        }
        if (range.start() > selection.start() || range.end() < selection.end()) {
            range = new Range(Math.min(range.start(), selection.start()), Math.max(range.end(), selection.end()));
        }
        List<DocSymbol> children = new ArrayList<>();
        if (tree instanceof ClassTree c) {
            for (Tree member : c.getMembers()) {
                symbol(v, new TreePath(path, member), children);
            }
        }
        String detail = "";
        if (element instanceof ExecutableElement x) {
            detail = "(" + String.join(", ", x.getParameters().stream()
                    .map(p -> p.asType() + " " + p.getSimpleName()).toList()) + ")"
                    + (x.getKind() == ElementKind.CONSTRUCTOR ? "" : " : " + x.getReturnType());
        } else if (element instanceof VariableElement) {
            detail = element.asType().toString();
        }
        out.add(new DocSymbol(simpleName(element), detail, element.getKind(), range, selection, children));
    }

    /** Names and keywords with their meaning, ordered by position and without overlaps. */
    public List<SemanticToken> semanticTokens(Unit unit) {
        View v = view(unit);
        if (v == null) {
            return List.of();
        }
        Map<Range, SemanticToken> byRange = new HashMap<>();
        Map<Element, Boolean> asyncCache = new IdentityHashMap<>();
        new NameScanner(v) {
            @Override
            void name(TreePath path, int[] derivedName) {
                Element e = trees.getElement(path);
                if (e == null || isHelper(e)) {
                    return;
                }
                String type = tokenType(e.getKind());
                if (type == null) {
                    return;
                }
                Set<String> modifiers = new HashSet<>();
                Tree leaf = path.getLeaf();
                if (leaf instanceof VariableTree || leaf instanceof MethodTree || leaf instanceof ClassTree) {
                    modifiers.add("declaration");
                }
                if (e.getModifiers().contains(Modifier.STATIC) && e.getKind() != ElementKind.PACKAGE) {
                    modifiers.add("static");
                }
                if (e instanceof VariableElement && (e.getModifiers().contains(Modifier.FINAL)
                        || e.getKind() == ElementKind.ENUM_CONSTANT)) {
                    modifiers.add("readonly");
                }
                if (elements.isDeprecated(e)) {
                    modifiers.add("deprecated");
                }
                if (e instanceof ExecutableElement && asyncCache.computeIfAbsent(e, x -> isAsyncMethod(x))) {
                    modifiers.add("async");
                }
                Range r = originalRange(v, derivedName[0], derivedName[1]);
                byRange.put(r, new SemanticToken(r, type, modifiers));
            }
        }.scan(new TreePath(v.cu), null);
        for (AsyncMethod m : v.unit.methods()) {
            for (var t : m.asyncModifiers()) {
                Range r = new Range(t.getStartIndex(), t.getStopIndex() + 1);
                byRange.put(r, new SemanticToken(r, "keyword", Set.of()));
                var option = AsyncMethod.optionOf(m.declaration(), t);
                if (m.cancellable() && option != null) {
                    var word = option.identifier().getStart();
                    Range w = new Range(word.getStartIndex(), word.getStopIndex() + 1);
                    byRange.put(w, new SemanticToken(w, "keyword", Set.of()));
                }
            }
            if (!v.unit.blanked().contains(m)) {
                for (var a : m.awaits()) {
                    var t = a.AWAIT().getSymbol();
                    Range r = new Range(t.getStartIndex(), t.getStopIndex() + 1);
                    byRange.put(r, new SemanticToken(r, "keyword", Set.of()));
                    var on = javaasync.grammar.JavaAsyncParserBase.onClauseOf(a);
                    if (on != null) {
                        var o = on.ON().getSymbol();
                        Range or = new Range(o.getStartIndex(), o.getStopIndex() + 1);
                        byRange.put(or, new SemanticToken(or, "keyword", Set.of()));
                    }
                }
                for (var loop : m.awaitLoops()) {
                    var t = loop.AWAIT().getSymbol();
                    Range r = new Range(t.getStartIndex(), t.getStopIndex() + 1);
                    byRange.put(r, new SemanticToken(r, "keyword", Set.of()));
                }
                for (var y : m.yieldReturns()) {
                    for (var t : List.of(y.YIELD().getSymbol(), y.RETURN().getSymbol())) {
                        Range r = new Range(t.getStartIndex(), t.getStopIndex() + 1);
                        byRange.put(r, new SemanticToken(r, "keyword", Set.of()));
                    }
                }
            }
        }
        List<SemanticToken> sorted = new ArrayList<>(byRange.values());
        sorted.sort(java.util.Comparator.comparingInt(t -> t.range().start()));
        List<SemanticToken> result = new ArrayList<>();
        int last = -1;
        for (SemanticToken t : sorted) {
            if (t.range().start() >= last) {
                result.add(t);
                last = t.range().end();
            }
        }
        return result;
    }

    private static String tokenType(ElementKind kind) {
        return switch (kind) {
            case CLASS, RECORD, CONSTRUCTOR -> "class";
            case INTERFACE, ANNOTATION_TYPE -> "interface";
            case ENUM -> "enum";
            case ENUM_CONSTANT -> "enumMember";
            case TYPE_PARAMETER -> "typeParameter";
            case PARAMETER -> "parameter";
            case LOCAL_VARIABLE, RESOURCE_VARIABLE, BINDING_VARIABLE, EXCEPTION_PARAMETER -> "variable";
            case FIELD, RECORD_COMPONENT -> "property";
            case METHOD -> "method";
            case PACKAGE -> "namespace";
            default -> null;
        };
    }

    /** True if the method is declared {@code async} in one of the documents. */
    private boolean isAsyncMethod(Element method) {
        TreePath path;
        try {
            path = trees.getPath(method);
        } catch (RuntimeException | AssertionError e) {
            return false;
        }
        if (path == null) {
            return false;
        }
        View v = viewsBySource.get(path.getCompilationUnit().getSourceFile().toUri());
        int[] name = v == null ? null : nameRange(v, path.getLeaf());
        if (name == null) {
            return false;
        }
        int start = originalRange(v, name[0], name[1]).start();
        return v.unit.methods().stream().anyMatch(m -> m.name().getStartIndex() == start);
    }

    // --- completion

    /**
     * What can be typed at {@code offset}, for a document in which the word at the cursor was replaced by
     * {@link #CURSOR} (so that it parses). Empty if that cannot be determined, e.g. the cursor is in a method that
     * has syntax errors.
     *
     * @param replace the word that was replaced
     * @param prefix  the part of the word before the cursor
     */
    public Optional<Completions> completionsAt(Unit unit, int offset, Range replace, String prefix) {
        View v = view(unit);
        if (v == null || inStub(v, offset)) {
            return Optional.empty();
        }
        int derived = derivedOffset(v, offset);
        TreePath select = findCursorSelect(v);
        if (select != null) {
            ExpressionTree receiver = select.getLeaf() instanceof MemberSelectTree s ? s.getExpression()
                    : ((MemberReferenceTree) select.getLeaf()).getQualifierExpression();
            return memberCompletions(select, new TreePath(select, receiver), replace, prefix);
        }
        int before = derived - 1;
        while (before >= 0 && Character.isWhitespace(v.derived.charAt(before))) {
            before--;
        }
        if (before >= 0 && v.derived.charAt(before) == '.') {
            return Optional.empty(); // after a dot, but the select did not survive: let the caller try another form
        }
        return scopeCompletions(v, offset, pathAt(v, derived), replace, prefix);
    }

    /** The member select or reference named by the cursor, also inside the trees of a statement that javac rejects. */
    private TreePath findCursorSelect(View v) {
        TreePath[] found = new TreePath[1];
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                if (found[0] == null && node.getIdentifier().contentEquals(CURSOR)) {
                    found[0] = getCurrentPath();
                }
                return super.visitMemberSelect(node, unused);
            }

            @Override
            public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                if (found[0] == null && node.getName().contentEquals(CURSOR)) {
                    found[0] = getCurrentPath();
                }
                return super.visitMemberReference(node, unused);
            }

            @Override
            public Void visitErroneous(com.sun.source.tree.ErroneousTree node, Void unused) {
                return scan(node.getErrorTrees(), unused);
            }
        }.scan(new TreePath(v.cu), null);
        return found[0];
    }

    private Optional<Completions> memberCompletions(TreePath selectPath, TreePath receiverPath, Range replace,
                                                     String prefix) {
        Element receiverElement = trees.getElement(receiverPath);
        TypeMirror type = trees.getTypeMirror(receiverPath);
        Scope scope = scopeFor(selectPath);
        List<Completions.Candidate> candidates = new ArrayList<>();
        if (receiverElement instanceof javax.lang.model.element.PackageElement pkg) {
            for (Element e : pkg.getEnclosedElements()) {
                if (e instanceof TypeElement t && t.getModifiers().contains(Modifier.PUBLIC) && !isHelper(e)) {
                    candidates.add(candidateOf(t, null));
                }
            }
            return Optional.of(new Completions(replace, prefix, true, candidates));
        }
        boolean typeName = receiverElement instanceof TypeElement;
        if (typeName) {
            type = receiverElement.asType();
        }
        if (type == null || type.getKind() == TypeKind.ERROR || type.getKind() == TypeKind.NONE
                || type.getKind() == TypeKind.PACKAGE) {
            return Optional.empty();
        }
        Map<String, Completions.Candidate> grouped = new java.util.LinkedHashMap<>();
        if (type.getKind() == TypeKind.ARRAY && !typeName) {
            grouped.put("FIELD length", new Completions.Candidate("length", ElementKind.FIELD, "int", "int length",
                    List.of(), false, false, 1));
        }
        for (Element e : membersOfType(type)) {
            ElementKind kind = e.getKind();
            if (kind == ElementKind.CONSTRUCTOR || kind == ElementKind.STATIC_INIT
                    || kind == ElementKind.INSTANCE_INIT || isHelper(e)) {
                continue;
            }
            boolean isStatic = e.getModifiers().contains(Modifier.STATIC);
            boolean isType = e instanceof TypeElement;
            // A type name offers static members and member types; an expression offers instance members.
            if (typeName ? !(isStatic || isType) : (isStatic || isType)) {
                continue;
            }
            if (!isAccessibleMember(scope, e, type)) {
                continue;
            }
            addGrouped(grouped, candidateOf(e, type));
        }
        candidates.addAll(grouped.values());
        return Optional.of(new Completions(replace, prefix, true, candidates));
    }

    private boolean isAccessibleMember(Scope scope, Element member, TypeMirror type) {
        if (member.getModifiers().contains(Modifier.PUBLIC)) {
            return true;
        }
        if (scope == null || !(type instanceof DeclaredType d)) {
            return !member.getModifiers().contains(Modifier.PRIVATE);
        }
        try {
            return trees.isAccessible(scope, member, d);
        } catch (RuntimeException | AssertionError e) {
            return true;
        }
    }

    /** All members of a type, as javac sees them; empty for types that have none. */
    private List<Element> membersOfType(TypeMirror type) {
        switch (type.getKind()) {
            case DECLARED:
                return new ArrayList<>(elements.getAllMembers((TypeElement) ((DeclaredType) type).asElement()));
            case TYPEVAR:
                return membersOfType(((TypeVariable) type).getUpperBound());
            case INTERSECTION: {
                List<Element> all = new ArrayList<>();
                for (TypeMirror bound : ((javax.lang.model.type.IntersectionType) type).getBounds()) {
                    all.addAll(membersOfType(bound));
                }
                return all;
            }
            case ARRAY: {
                TypeElement object = elements.getTypeElement("java.lang.Object");
                return object == null ? List.of() : new ArrayList<>(elements.getAllMembers(object));
            }
            default:
                return List.of();
        }
    }

    private static void addGrouped(Map<String, Completions.Candidate> grouped, Completions.Candidate c) {
        String key = c.kind() + " " + c.name();
        Completions.Candidate previous = grouped.get(key);
        if (previous == null) {
            grouped.put(key, c);
        } else if (c.kind() == ElementKind.METHOD) {
            grouped.put(key, new Completions.Candidate(previous.name(), previous.kind(), previous.type(),
                    previous.detail(), previous.parameters(), previous.isStatic(), previous.deprecated(),
                    previous.overloads() + 1));
        }
    }

    private Completions.Candidate candidateOf(Element e, TypeMirror owner) {
        TypeMirror type = e.asType();
        if (owner instanceof DeclaredType d && !(e instanceof TypeElement)) {
            try {
                type = types.asMemberOf(d, e);
            } catch (IllegalArgumentException ex) {
                type = e.asType();
            }
        }
        String name = simpleName(e);
        List<String> parameters = List.of();
        String typeText;
        String detail;
        if (e instanceof ExecutableElement x) {
            List<? extends TypeMirror> parameterTypes = type instanceof ExecutableType xt ? xt.getParameterTypes()
                    : x.getParameters().stream().map(Element::asType).toList();
            typeText = (type instanceof ExecutableType xt ? xt.getReturnType() : x.getReturnType()).toString();
            parameters = x.getParameters().stream().map(p -> p.getSimpleName().toString()).toList();
            List<String> shown = new ArrayList<>();
            for (int i = 0; i < parameterTypes.size() && i < parameters.size(); i++) {
                shown.add(parameterTypes.get(i) + " " + parameters.get(i));
            }
            detail = typeText + " " + name + "(" + String.join(", ", shown) + ")";
        } else if (e instanceof TypeElement t) {
            typeText = t.getQualifiedName().toString();
            detail = typeText;
        } else {
            typeText = type.toString();
            detail = typeText + " " + name;
        }
        return new Completions.Candidate(name, e.getKind(), typeText, detail, parameters,
                e.getModifiers().contains(Modifier.STATIC), elements.isDeprecated(e), 1);
    }

    private Scope scopeFor(TreePath path) {
        for (TreePath p = path; p != null; p = p.getParentPath()) {
            try {
                Scope scope = trees.getScope(p);
                if (scope != null) {
                    return scope;
                }
            } catch (RuntimeException | AssertionError e) {
                // javac cannot build an environment for every kind of tree
            }
        }
        return null;
    }

    private Optional<Completions> scopeCompletions(View v, int offset, TreePath path, Range replace, String prefix) {
        Scope scope = scopeFor(path);
        if (scope == null) {
            return Optional.empty();
        }
        List<Completions.Candidate> candidates = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Scope s = scope; s != null; s = s.getEnclosingScope()) {
            for (Element e : s.getLocalElements()) {
                if (LOCALS.contains(e.getKind()) && !isHelper(e) && names.add(e.getSimpleName().toString())) {
                    candidates.add(new Completions.Candidate(e.getSimpleName().toString(), e.getKind(),
                            e.asType().toString(), e.asType() + " " + e.getSimpleName(), List.of(), false, false, 1));
                }
            }
        }
        Map<String, Completions.Candidate> grouped = new java.util.LinkedHashMap<>();
        for (TypeElement type = scope.getEnclosingClass(); type != null; type = outerType(type)) {
            for (Element e : elements.getAllMembers(type)) {
                if (!MEMBER_KINDS.contains(e.getKind()) || isHelper(e) || !accessible(scope, e, type)) {
                    continue;
                }
                addGrouped(grouped, candidateOf(e, type.asType()));
            }
        }
        candidates.addAll(grouped.values());
        Set<String> typeNames = new HashSet<>();
        for (TypeElement t : visibleTypes(v)) {
            if (typeNames.add(t.getSimpleName().toString())) {
                candidates.add(candidateOf(t, null));
            }
        }
        boolean inMethod = scope.getEnclosingMethod() != null;
        boolean inClass = scope.getEnclosingClass() != null;
        List<String> keywords = inMethod ? STATEMENT_KEYWORDS : inClass ? MEMBER_KEYWORDS : TOP_LEVEL_KEYWORDS;
        for (String k : keywords) {
            candidates.add(new Completions.Candidate(k, ElementKind.OTHER, "", k, List.of(), false, false, 1));
        }
        if (!inMethod && inClass) {
            candidates.add(new Completions.Candidate("async", ElementKind.OTHER, "", "async", List.of(), false,
                    false, 1));
        }
        if (inMethod && inAsyncBody(v, offset)) {
            candidates.add(new Completions.Candidate("await", ElementKind.OTHER, "", "await", List.of(), false,
                    false, 1));
        }
        return Optional.of(new Completions(replace, prefix, false, candidates));
    }

    private static boolean inAsyncBody(View v, int offset) {
        for (AsyncMethod m : v.unit.methods()) {
            if (m.hasBody() && m.body().getStart() != null
                    && m.body().getStop() != null && offset >= m.body().getStart().getStartIndex()
                    && offset <= m.body().getStop().getStopIndex()) {
                return true;
            }
        }
        return false;
    }

    /** Types that a simple name can refer to: the package of the file, {@code java.lang} and the imports. */
    private List<TypeElement> visibleTypes(View v) {
        List<TypeElement> result = new ArrayList<>();
        String pkg = v.cu.getPackageName() == null ? "" : v.cu.getPackageName().toString();
        List<String> packages = new ArrayList<>(List.of(pkg, "java.lang"));
        for (ImportTree i : v.cu.getImports()) {
            String name = i.getQualifiedIdentifier().toString();
            if (i.isStatic()) {
                continue;
            }
            if (name.endsWith(".*")) {
                packages.add(name.substring(0, name.length() - 2));
            } else {
                TypeElement t = elements.getTypeElement(name);
                if (t != null) {
                    result.add(t);
                }
            }
        }
        for (String name : packages) {
            javax.lang.model.element.PackageElement p = elements.getPackageElement(name);
            if (p == null) {
                continue;
            }
            for (Element e : p.getEnclosedElements()) {
                if (e instanceof TypeElement t && !isHelper(t)
                        && (t.getModifiers().contains(Modifier.PUBLIC) || name.equals(pkg))) {
                    result.add(t);
                }
            }
        }
        return result;
    }

    // --- signature help

    /** The signatures of the call whose arguments contain {@code offset}. */
    public Optional<Signatures> signatureAt(Unit unit, int offset) {
        View v = view(unit);
        if (v == null || inStub(v, offset)) {
            return Optional.empty();
        }
        int derived = derivedOffset(v, offset);
        String text = v.derived;
        for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
            Tree leaf = p.getLeaf();
            List<? extends ExpressionTree> args;
            ExpressionTree select;
            if (leaf instanceof MethodInvocationTree call) {
                args = call.getArguments();
                select = call.getMethodSelect();
                if (isHelperName(new TreePath(p, select))) {
                    continue; // what stands in for 'await'
                }
            } else if (leaf instanceof NewClassTree created) {
                args = created.getArguments();
                select = created.getIdentifier();
            } else {
                continue;
            }
            long selectEnd = positions.getEndPosition(v.cu, select);
            long end = positions.getEndPosition(v.cu, leaf);
            if (selectEnd < 0 || end < 0) {
                continue;
            }
            int paren = (int) selectEnd;
            while (paren < text.length() && Character.isWhitespace(text.charAt(paren))) {
                paren++;
            }
            if (paren >= text.length() || text.charAt(paren) != '(' || derived <= paren) {
                continue;
            }
            return signaturesOf(v, p, leaf, select, args, derived, text);
        }
        return Optional.empty();
    }

    private Optional<Signatures> signaturesOf(View v, TreePath callPath, Tree call, ExpressionTree select,
                                              List<? extends ExpressionTree> args, int derived, String text) {
        Element resolved = trees.getElement(callPath);
        ExecutableElement resolvedMethod = resolved instanceof ExecutableElement x ? x : null;
        List<ExecutableElement> overloads = new ArrayList<>();
        TypeMirror receiver = null;
        if (call instanceof NewClassTree created) {
            Element type = trees.getElement(new TreePath(callPath, created.getIdentifier()));
            if (resolvedMethod != null) {
                type = resolvedMethod.getEnclosingElement();
            }
            if (type instanceof TypeElement t) {
                overloads.addAll(ElementFilter.constructorsIn(t.getEnclosedElements()));
                receiver = t.asType();
            }
        } else if (select instanceof MemberSelectTree s) {
            TreePath receiverPath = new TreePath(new TreePath(callPath, select), s.getExpression());
            Element receiverElement = trees.getElement(receiverPath);
            receiver = trees.getTypeMirror(receiverPath);
            if (receiverElement instanceof TypeElement t) {
                receiver = t.asType();
            }
            String name = s.getIdentifier().toString();
            if (receiver != null && receiver.getKind() != TypeKind.ERROR) {
                for (Element e : membersOfType(receiver)) {
                    if (e instanceof ExecutableElement x && x.getKind() == ElementKind.METHOD
                            && x.getSimpleName().contentEquals(name) && !isHelper(x)) {
                        overloads.add(x);
                    }
                }
            }
        } else if (select instanceof IdentifierTree id) {
            String name = id.getName().toString();
            if (resolvedMethod != null && resolvedMethod.getKind() == ElementKind.CONSTRUCTOR) {
                overloads.addAll(ElementFilter.constructorsIn(
                        resolvedMethod.getEnclosingElement().getEnclosedElements()));
            } else if (!name.equals("this") && !name.equals("super")) {
                Scope scope = scopeFor(callPath);
                for (TypeElement t = scope == null ? null : scope.getEnclosingClass(); t != null; t = outerType(t)) {
                    for (Element e : elements.getAllMembers(t)) {
                        if (e instanceof ExecutableElement x && x.getKind() == ElementKind.METHOD
                                && x.getSimpleName().contentEquals(name) && !isHelper(x)) {
                            overloads.add(x);
                        }
                    }
                    if (!overloads.isEmpty()) {
                        receiver = t.asType();
                        break;
                    }
                }
            }
        }
        if (resolvedMethod != null && !overloads.contains(resolvedMethod)) {
            overloads.add(resolvedMethod);
        }
        if (overloads.isEmpty()) {
            return Optional.empty();
        }
        int active = 0;
        for (ExpressionTree arg : args) {
            long e = positions.getEndPosition(v.cu, arg);
            if (e >= 0 && e <= derived && text.substring((int) e, derived).indexOf(',') >= 0) {
                active++;
            }
        }
        int chosen = -1;
        int firstFit = -1;
        List<Signatures.Signature> signatures = new ArrayList<>();
        for (int i = 0; i < overloads.size(); i++) {
            ExecutableElement x = overloads.get(i);
            if (x.equals(resolvedMethod)) {
                chosen = i;
            }
            if (firstFit < 0 && (x.getParameters().size() >= args.size() || x.isVarArgs())) {
                firstFit = i;
            }
            signatures.add(signatureOf(x, receiver));
        }
        if (chosen < 0) {
            chosen = Math.max(firstFit, 0);
        }
        ExecutableElement shown = overloads.get(chosen);
        int parameterCount = shown.getParameters().size();
        if (shown.isVarArgs() && parameterCount > 0 && active >= parameterCount) {
            active = parameterCount - 1;
        }
        return Optional.of(new Signatures(signatures, chosen, active));
    }

    private Signatures.Signature signatureOf(ExecutableElement x, TypeMirror receiver) {
        TypeMirror type = x.asType();
        if (receiver instanceof DeclaredType d) {
            try {
                type = types.asMemberOf(d, x);
            } catch (IllegalArgumentException e) {
                type = x.asType();
            }
        }
        List<? extends TypeMirror> parameterTypes = type instanceof ExecutableType xt ? xt.getParameterTypes()
                : x.getParameters().stream().map(Element::asType).toList();
        List<String> parameters = new ArrayList<>();
        for (int i = 0; i < x.getParameters().size() && i < parameterTypes.size(); i++) {
            String typeText = parameterTypes.get(i).toString();
            if (x.isVarArgs() && i == x.getParameters().size() - 1 && typeText.endsWith("[]")) {
                typeText = typeText.substring(0, typeText.length() - 2) + "...";
            }
            parameters.add(typeText + " " + x.getParameters().get(i).getSimpleName());
        }
        String ret = x.getKind() == ElementKind.CONSTRUCTOR ? ""
                : (type instanceof ExecutableType xt ? xt.getReturnType() : x.getReturnType()) + " ";
        String label = ret + simpleName(x) + "(" + String.join(", ", parameters) + ")";
        return new Signatures.Signature(label, parameters, docOf(x));
    }

    // ---------------------------------------------------------------------------------------------------------
    // Describing elements

    /** The helper that stands in for {@code await} in the desugared view is not something the user wrote. */
    private static boolean isHelper(Element element) {
        for (Element e = element; e != null; e = e.getEnclosingElement()) {
            if (e.getSimpleName().toString().startsWith("javaasync$")) {
                return true;
            }
        }
        return false;
    }

    private static String simpleName(Element element) {
        String name = element.getSimpleName().toString();
        return name.equals("<init>") ? element.getEnclosingElement().getSimpleName().toString() : name;
    }

    private static Optional<String> elementType(Element element) {
        if (element instanceof ExecutableElement x) {
            return x.getKind() == ElementKind.CONSTRUCTOR ? Optional.empty()
                    : Optional.of(x.getReturnType().toString());
        }
        if (element instanceof VariableElement) {
            return Optional.of(element.asType().toString());
        }
        return Optional.empty();
    }

    private static String describe(Element element) {
        if (element instanceof ExecutableElement x) {
            StringBuilder sb = new StringBuilder();
            if (x.getKind() != ElementKind.CONSTRUCTOR) {
                sb.append(x.getReturnType()).append(' ');
            }
            sb.append(simpleName(x)).append('(');
            for (int i = 0; i < x.getParameters().size(); i++) {
                VariableElement p = x.getParameters().get(i);
                sb.append(i == 0 ? "" : ", ").append(p.asType()).append(' ').append(p.getSimpleName());
            }
            return sb.append(')').toString();
        }
        if (element instanceof VariableElement) {
            return element.asType() + " " + element.getSimpleName();
        }
        if (element instanceof TypeElement t) {
            return t.getKind().toString().toLowerCase(Locale.ROOT).replace('_', ' ') + " " + t.getQualifiedName();
        }
        return element.getKind().toString().toLowerCase(Locale.ROOT) + " " + element;
    }

    private Optional<Location> declaration(Element element) {
        TreePath path;
        try {
            path = trees.getPath(element);
        } catch (RuntimeException | AssertionError e) {
            return Optional.empty();
        }
        if (path == null) {
            return Optional.empty();
        }
        View v = viewsBySource.get(path.getCompilationUnit().getSourceFile().toUri());
        if (v == null) {
            return Optional.empty(); // the helper
        }
        int[] name = nameRange(v, path.getLeaf());
        if (name == null) {
            return Optional.empty();
        }
        return Optional.of(new Location(v.unit.id(), originalRange(v, name[0], name[1])));
    }

    private ScopeInfo describe(Scope scope) {
        List<ScopeInfo.Variable> variables = new ArrayList<>();
        for (Scope s = scope; s != null; s = s.getEnclosingScope()) {
            for (Element e : s.getLocalElements()) {
                if (LOCALS.contains(e.getKind()) && !isHelper(e)) {
                    variables.add(new ScopeInfo.Variable(e.getSimpleName().toString(), e.asType().toString(),
                            e.getKind()));
                }
            }
        }
        List<ScopeInfo.Member> members = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (TypeElement type = scope.getEnclosingClass(); type != null; type = outerType(type)) {
            for (Element e : elements.getAllMembers(type)) {
                if (!MEMBER_KINDS.contains(e.getKind()) || isHelper(e)
                        || !accessible(scope, e, type)) {
                    continue;
                }
                ScopeInfo.Member m = new ScopeInfo.Member(e.getSimpleName().toString(), e.getKind(),
                        e instanceof TypeElement t ? t.getQualifiedName().toString()
                                : elementType(e).orElse(e.asType().toString()));
                if (seen.add(m.kind() + " " + m.name() + " " + e.asType())) {
                    members.add(m);
                }
            }
        }
        TypeElement enclosingClass = scope.getEnclosingClass();
        ExecutableElement enclosingMethod = scope.getEnclosingMethod();
        return new ScopeInfo(Optional.ofNullable(enclosingClass).map(c -> c.getQualifiedName().toString()),
                Optional.ofNullable(enclosingMethod).map(m -> simpleName(m)), variables, members);
    }

    private boolean accessible(Scope scope, Element member, TypeElement type) {
        try {
            return trees.isAccessible(scope, member, (DeclaredType) type.asType());
        } catch (RuntimeException | AssertionError e) {
            return true;
        }
    }

    private static TypeElement outerType(TypeElement type) {
        Element outer = type.getEnclosingElement();
        while (outer != null && !(outer instanceof TypeElement)) {
            outer = outer.getEnclosingElement();
        }
        return (TypeElement) outer;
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

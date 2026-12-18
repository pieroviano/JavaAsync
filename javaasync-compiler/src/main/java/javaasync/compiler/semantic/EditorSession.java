package javaasync.compiler.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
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
import javaasync.compiler.ide.ElementInfo;
import javaasync.compiler.ide.Location;
import javaasync.compiler.ide.Problem;
import javaasync.compiler.ide.Range;
import javaasync.compiler.ide.ScopeInfo;
import javaasync.compiler.ide.TypeInfo;
import javaasync.compiler.parse.ParsedUnit;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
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
     */
    public record Unit(String id, ParsedUnit parsed, String outputPath, List<AsyncMethod> methods,
                       Set<AsyncMethod> blanked) {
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
        javax.tools.JavaCompiler javac = JavacAttribution.systemCompiler();
        List<JavaFileObject> sources = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            OffsetMap map = Desugarer.desugar(u.parsed(), u.methods(), u.blanked());
            View view = new View(u, map, map.apply());
            // A directory per unit: two files may declare the same class, and javac then reports it.
            JavaFileObject file = new Source("u" + i + "/" + u.outputPath(), view.derived);
            views.put(u, view);
            viewsBySource.put(file.toUri(), view);
            sources.add(file);
        }
        sources.add(new Source(Desugarer.HELPER_PATH, Desugarer.HELPER_SOURCE));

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
                        end = Math.min(await.getStop().getStopIndex() + 1, text.length());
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
        Diagnostic diagnostic = Diagnostic.error(DiagnosticCode.JAVA, v.unit.parsed().source().name(), line,
                at - lineStart + 1, message);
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
        int derived = derivedOffset(v, offset);
        for (TreePath p = pathAt(v, derived); p != null; p = p.getParentPath()) {
            int[] name = nameRange(v, p.getLeaf());
            if (name == null || derived < name[0] || derived >= name[1]) {
                continue;
            }
            Element element = trees.getElement(p);
            if (element == null || isHelper(element)) {
                continue;
            }
            return Optional.of(new ElementInfo(simpleName(element), element.getKind(), describe(element),
                    elementType(element), originalRange(v, name[0], name[1]), declaration(element)));
        }
        return Optional.empty();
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
            if (v.unit.blanked().contains(m) && m.body() != null && m.body().block() != null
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

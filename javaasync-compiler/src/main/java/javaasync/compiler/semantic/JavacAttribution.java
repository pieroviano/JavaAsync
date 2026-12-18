package javaasync.compiler.semantic;

import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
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
import java.util.ArrayList;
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
import javaasync.compiler.parse.ParsedUnit;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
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

    private JavacAttribution() {
    }

    public static Result attribute(List<Unit> units, List<Path> classPath) {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) {
            throw new IllegalStateException("JavaAsync needs the Java compiler: run it on a JDK, not a JRE");
        }
        // By URI: javac wraps the file objects it is given, so identity does not survive.
        Map<URI, Unit> unitsBySource = new HashMap<>();
        Map<Unit, OffsetMap> maps = new IdentityHashMap<>();
        List<JavaFileObject> sources = new ArrayList<>();
        for (Unit u : units) {
            OffsetMap map = Desugarer.desugar(u.parsed(), u.methods());
            JavaFileObject file = new Source(u.outputPath(), map.apply());
            maps.put(u, map);
            unitsBySource.put(file.toUri(), u);
            sources.add(file);
        }
        sources.add(new Source(Desugarer.HELPER_PATH, Desugarer.HELPER_SOURCE));

        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        try (StandardJavaFileManager files =
                     javac.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8)) {
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, classPath);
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
                return new Result(List.of(), errors);
            }

            Map<Unit, SemanticModel> models = new IdentityHashMap<>();
            for (CompilationUnitTree cu : trees) {
                Unit u = unitsBySource.get(cu.getSourceFile().toUri());
                if (u != null) {
                    models.put(u, new Collector(Trees.instance(task), cu, u, maps.get(u)).collect());
                }
            }
            return new Result(units.stream().map(models::get).toList(), List.of());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Diagnostic toDiagnostic(javax.tools.Diagnostic<? extends JavaFileObject> d,
                                           Map<URI, Unit> unitsBySource, Map<Unit, OffsetMap> maps) {
        String message = "javac: " + d.getMessage(Locale.ROOT);
        Unit u = d.getSource() == null ? null : unitsBySource.get(d.getSource().toUri());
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
        return Diagnostic.error(DiagnosticCode.JAVA, u.parsed().source().name(), line, offset - lineStart + 1,
                message);
    }

    /** Collects the facts about one compilation unit. */
    private static final class Collector {
        private final Trees trees;
        private final SourcePositions positions;
        private final CompilationUnitTree cu;
        private final OffsetMap map;
        private final Map<Integer, Integer> bodyStarts = new HashMap<>(); // derived offset -> original offset
        private final Set<Element> hoisted = new HashSet<>();
        private final Map<Integer, Optional<String>> awaitTypes = new HashMap<>();
        private final Set<Integer> hoistedReferences = new HashSet<>();
        private final Map<Integer, Map<String, Optional<String>>> variableTypes = new HashMap<>();

        Collector(Trees trees, CompilationUnitTree cu, Unit unit, OffsetMap map) {
            this.trees = trees;
            this.positions = trees.getSourcePositions();
            this.cu = cu;
            this.map = map;
            for (AsyncMethod m : unit.methods()) {
                int original = m.body().getStart().getStartIndex();
                bodyStarts.put(map.toDerived(original), original);
            }
        }

        SemanticModel collect() {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitBlock(BlockTree block, Void unused) {
                    Integer original = bodyStarts.get((int) positions.getStartPosition(cu, block));
                    if (original != null) {
                        collectVariables(original, block, getCurrentPath());
                    }
                    return super.visitBlock(block, unused);
                }
            }.scan(cu, null);

            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitIdentifier(IdentifierTree identifier, Void unused) {
                    if (hoisted.contains(trees.getElement(getCurrentPath()))) {
                        hoistedReferences.add(original(identifier));
                    }
                    return super.visitIdentifier(identifier, unused);
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                    Element method = trees.getElement(getCurrentPath());
                    if (method != null && method.getSimpleName().contentEquals("await")
                            && method.getEnclosingElement() instanceof TypeElement owner
                            && owner.getQualifiedName().contentEquals(Desugarer.HELPER_CLASS)) {
                        awaitTypes.put(original(invocation),
                                TypePrinter.print(trees.getTypeMirror(getCurrentPath())));
                    }
                    return super.visitMethodInvocation(invocation, unused);
                }
            }.scan(cu, null);

            return new SemanticModel(awaitTypes, hoistedReferences, variableTypes);
        }

        /** The parameters of the async method and the locals declared directly in its body. */
        private void collectVariables(int bodyOffset, BlockTree body, TreePath bodyPath) {
            Map<String, Optional<String>> types = new HashMap<>();
            TreePath p = bodyPath;
            while (p != null && p.getLeaf().getKind() != Tree.Kind.METHOD) {
                p = p.getParentPath();
            }
            if (p != null) {
                for (VariableTree parameter : ((MethodTree) p.getLeaf()).getParameters()) {
                    addVariable(types, trees.getElement(new TreePath(p, parameter)));
                }
            }
            for (StatementTree s : body.getStatements()) {
                if (s instanceof VariableTree) {
                    addVariable(types, trees.getElement(new TreePath(bodyPath, s)));
                }
            }
            variableTypes.put(bodyOffset, types);
        }

        private void addVariable(Map<String, Optional<String>> types, Element variable) {
            if (variable != null && (variable.getKind() == ElementKind.PARAMETER
                    || variable.getKind() == ElementKind.LOCAL_VARIABLE)) {
                hoisted.add(variable);
                types.put(variable.getSimpleName().toString(), TypePrinter.print(variable.asType()));
            }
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

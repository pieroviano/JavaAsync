package javaasync.lsp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javaasync.compiler.ide.Analysis;
import javaasync.compiler.ide.MethodInfo;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;

/**
 * Quick fixes for the diagnostics of JavaAsync: the async/await rules (JA1xxx) and the few javac errors that come
 * from forgetting {@code await}, {@code async} or an import.
 */
final class QuickFixes {

    /** Types of the JDK that async code uses most; the import is offered when the name cannot be found. */
    private static final Map<String, String> IMPORTS = Map.ofEntries(
            Map.entry("CompletableFuture", "java.util.concurrent"), Map.entry("CompletionStage", "java.util.concurrent"),
            Map.entry("ExecutionException", "java.util.concurrent"), Map.entry("TimeoutException", "java.util.concurrent"),
            Map.entry("CompletionException", "java.util.concurrent"), Map.entry("Executor", "java.util.concurrent"),
            Map.entry("ExecutorService", "java.util.concurrent"), Map.entry("Executors", "java.util.concurrent"),
            Map.entry("TimeUnit", "java.util.concurrent"), Map.entry("List", "java.util"),
            Map.entry("ArrayList", "java.util"), Map.entry("Map", "java.util"), Map.entry("HashMap", "java.util"),
            Map.entry("Set", "java.util"), Map.entry("HashSet", "java.util"), Map.entry("Optional", "java.util"),
            Map.entry("Duration", "java.time"), Map.entry("Path", "java.nio.file"), Map.entry("Files", "java.nio.file"));

    private static final Pattern RETURN_TYPE = Pattern.compile("async method '(\\w+)' must return .* found '(.*)'", Pattern.DOTALL);
    private static final Pattern MISSING_CLASS = Pattern.compile("symbol:\\s+class\\s+(\\w+)");
    private static final Pattern FUTURE_MISMATCH = Pattern.compile(
            "incompatible types: (?:[\\w.]*\\.)?(?:CompletableFuture|CompletionStage)<.*> cannot be converted to",
            Pattern.DOTALL);
    private static final Pattern SIMPLE_EXPRESSION = Pattern.compile(
            "[\\w$.]+(\\((.|\\R)*\\))?(\\.[\\w$]+(\\((.|\\R)*\\))?)*");
    private static final Pattern WORD_ASYNC = Pattern.compile("\\basync\\b");

    private final String uri;
    private final String text;
    private final LineIndex index;
    private final Analysis analysis;

    QuickFixes(String uri, String text, Analysis analysis) {
        this.uri = uri;
        this.text = text;
        this.index = new LineIndex(text);
        this.analysis = analysis;
    }

    List<CodeAction> fixes(List<Diagnostic> diagnostics) {
        List<CodeAction> actions = new ArrayList<>();
        for (Diagnostic d : diagnostics) {
            String code = d.getCode() == null || d.getCode().getLeft() == null ? "" : d.getCode().getLeft();
            int start = offset(d.getRange().getStart());
            int end = Math.max(start, offset(d.getRange().getEnd()));
            switch (code) {
                case "JA1001", "JA1002" -> removeToken(actions, d, "Remove 'async'", start, end);
                case "JA1003" -> removeAsyncOfMethod(actions, d, start);
                case "JA1006" -> removeToken(actions, d, "Remove 'synchronized'", start, end);
                case "JA1005" -> removeThrows(actions, d, start);
                case "JA1004" -> changeReturnType(actions, d, start);
                case "JA0002" -> javac(actions, d, start, end);
                default -> { }
            }
            makeMethodAsync(actions, d, start, end);
        }
        return actions;
    }

    // --- the fixes

    private void removeToken(List<CodeAction> actions, Diagnostic d, String title, int start, int end) {
        int to = end;
        while (to < text.length() && (text.charAt(to) == ' ' || text.charAt(to) == '\t')) {
            to++;
        }
        actions.add(action(title, d, List.of(edit(start, to, ""))));
    }

    private void removeAsyncOfMethod(List<CodeAction> actions, Diagnostic d, int nameStart) {
        Optional<MethodInfo> method = analysis.methodAt(nameStart);
        if (method.isEmpty()) {
            return;
        }
        int from = method.get().declaration().start();
        Matcher m = WORD_ASYNC.matcher(text.substring(from, nameStart));
        if (m.find()) {
            removeToken(actions, d, "Remove 'async'", from + m.start(), from + m.end());
        }
    }

    private void removeThrows(List<CodeAction> actions, Diagnostic d, int throwsStart) {
        int brace = text.indexOf('{', throwsStart);
        if (brace < 0) {
            return;
        }
        int start = throwsStart;
        while (start > 0 && Character.isWhitespace(text.charAt(start - 1))) {
            start--;
        }
        actions.add(action("Remove the 'throws' clause", d, List.of(edit(start, brace, " "))));
    }

    private void changeReturnType(List<CodeAction> actions, Diagnostic d, int start) {
        Matcher m = RETURN_TYPE.matcher(message(d));
        if (!m.find()) {
            return;
        }
        String found = m.group(2);
        if (!text.startsWith(found, start) || found.startsWith("CompletableFuture")
                || found.startsWith("java.util.concurrent.CompletableFuture")
                || found.startsWith("CompletionStage") || found.startsWith("java.util.concurrent.CompletionStage")) {
            return;
        }
        String wrapped = wrap(found);
        List<TextEdit> edits = new ArrayList<>();
        edits.add(edit(start, start + found.length(), wrapped));
        importIfMissing("java.util.concurrent", "CompletableFuture").ifPresent(edits::add);
        actions.add(action("Change the return type to " + wrapped, d, edits));
    }

    private void javac(List<CodeAction> actions, Diagnostic d, int start, int end) {
        String message = message(d);
        if (FUTURE_MISMATCH.matcher(message).find() && end > start
                && analysis.methodAt(start).map(MethodInfo::bodyAsync).orElse(false)) {
            String expression = text.substring(start, end);
            List<TextEdit> edits = SIMPLE_EXPRESSION.matcher(expression).matches()
                    ? List.of(edit(start, start, "await "))
                    : List.of(edit(start, start, "await ("), edit(end, end, ")"));
            actions.add(action("Add 'await'", d, edits));
            return;
        }
        Matcher m = MISSING_CLASS.matcher(message);
        if (m.find() && IMPORTS.containsKey(m.group(1))) {
            String name = m.group(1);
            importIfMissing(IMPORTS.get(name), name).ifPresent(
                    e -> actions.add(action("Import " + IMPORTS.get(name) + "." + name, d, List.of(e))));
        }
    }

    /** {@code await} used in a method that is not async: it parses as a name, so the errors vary; offer the fix. */
    private void makeMethodAsync(List<CodeAction> actions, Diagnostic d, int start, int end) {
        int line = d.getRange().getStart().getLine();
        int lineStart = offset(new Position(line, 0));
        int lineEnd = text.indexOf('\n', lineStart) < 0 ? text.length() : text.indexOf('\n', lineStart);
        String lineText = text.substring(lineStart, lineEnd);
        if (!Pattern.compile("\\bawait\\b").matcher(lineText).find()) {
            return;
        }
        Optional<MethodInfo> method = analysis.methodAt(start);
        if (method.isEmpty() || method.get().async() || method.get().returnType().isEmpty()
                || method.get().bodyAsync()) {
            return;
        }
        MethodInfo info = method.get();
        javaasync.compiler.ide.Range rt = info.returnType().get();
        String current = text.substring(rt.start(), rt.end());
        List<TextEdit> edits = new ArrayList<>();
        // Next to the other modifiers, unless type parameters come between them and the return type.
        boolean typeParameters = text.substring(info.declaration().start(), rt.start()).stripTrailing().endsWith(">");
        boolean future = current.startsWith("CompletableFuture<") || current.startsWith("java.util.concurrent.CompletableFuture<")
                || current.startsWith("CompletionStage<") || current.startsWith("java.util.concurrent.CompletionStage<");
        if (typeParameters) {
            edits.add(edit(info.modifiersStart(), info.modifiersStart(), "async "));
        }
        String inserted = typeParameters ? "" : "async ";
        if (future) {
            if (!typeParameters) {
                edits.add(edit(rt.start(), rt.start(), inserted));
            }
        } else {
            edits.add(edit(rt.start(), rt.end(), inserted + wrap(current)));
            importIfMissing("java.util.concurrent", "CompletableFuture").ifPresent(edits::add);
        }
        actions.add(action("Make '" + info.name() + "' async", d, edits));
    }

    // --- helpers

    /** {@code CompletableFuture<T>} for a type, boxing primitives; futures are converted rather than nested. */
    static String wrap(String type) {
        String t = type.strip();
        switch (t) {
            case "void":
                return "CompletableFuture<Void>";
            case "int":
                return "CompletableFuture<Integer>";
            case "char":
                return "CompletableFuture<Character>";
            case "boolean", "byte", "short", "long", "float", "double":
                return "CompletableFuture<" + Character.toUpperCase(t.charAt(0)) + t.substring(1) + ">";
            default:
                break;
        }
        for (String future : new String[] {"CompletionStage<", "Future<", "java.util.concurrent.CompletionStage<",
                "java.util.concurrent.Future<"}) {
            if (t.startsWith(future) && t.endsWith(">")) {
                return "CompletableFuture<" + t.substring(future.length());
            }
        }
        return "CompletableFuture<" + t + ">";
    }

    /** An edit that adds the import, or nothing if the name is imported already. */
    private Optional<TextEdit> importIfMissing(String pkg, String name) {
        String single = "import " + pkg + "." + name + ";";
        String star = "import " + pkg + ".*;";
        if (text.contains(single) || text.contains(star)) {
            return Optional.empty();
        }
        int insertAt = 0;
        String prefix = "";
        String suffix = "";
        Matcher imports = Pattern.compile("(?m)^import\\s[^;]*;[ \\t]*\\R?").matcher(text);
        int lastImportEnd = -1;
        while (imports.find()) {
            lastImportEnd = imports.end();
        }
        if (lastImportEnd >= 0) {
            insertAt = lastImportEnd;
            if (insertAt > 0 && text.charAt(insertAt - 1) != '\n' && text.charAt(insertAt - 1) != '\r') {
                prefix = "\n";
            }
            suffix = "\n";
        } else {
            Matcher pkgDecl = Pattern.compile("(?m)^package\\s[^;]*;[ \\t]*\\R?").matcher(text);
            if (pkgDecl.find()) {
                insertAt = pkgDecl.end();
                prefix = text.charAt(insertAt - 1) == '\n' ? "\n" : "\n\n";
                suffix = "\n";
            } else {
                suffix = "\n\n";
            }
        }
        return Optional.of(edit(insertAt, insertAt, prefix + single + suffix));
    }

    private static String message(Diagnostic d) {
        return d.getMessage().isLeft() ? d.getMessage().getLeft() : d.getMessage().getRight().getValue();
    }

    private int offset(Position p) {
        return index.offset(p.getLine() + 1, p.getCharacter() + 1);
    }

    private TextEdit edit(int start, int end, String newText) {
        return new TextEdit(new Range(index.position(start), index.position(end)), newText);
    }

    private CodeAction action(String title, Diagnostic d, List<TextEdit> edits) {
        CodeAction a = new CodeAction(title);
        a.setKind(CodeActionKind.QuickFix);
        a.setDiagnostics(List.of(d));
        a.setEdit(new WorkspaceEdit(Map.of(uri, edits)));
        return a;
    }
}

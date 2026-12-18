package javaasync.lsp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import javaasync.compiler.ide.Analysis;
import javaasync.compiler.ide.AwaitInfo;
import javaasync.compiler.ide.Completions;
import javaasync.compiler.ide.DocSymbol;
import javaasync.compiler.ide.ElementInfo;
import javaasync.compiler.ide.Reference;
import javaasync.compiler.ide.ScopeInfo;
import javaasync.compiler.ide.SemanticToken;
import javaasync.compiler.ide.Signatures;
import javaasync.compiler.ide.TypeInfo;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.ElementKind;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionItemTag;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightKind;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.ParameterInformation;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensLegend;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;

/**
 * The language features inside {@code .jasync} documents: hover, completion, signature help, definition, outline,
 * folding, highlights, semantic tokens, quick fixes and rename. Each call answers for the text as it is now; call
 * on the compiler thread.
 */
final class LanguageFeatures {

    static final List<String> TOKEN_TYPES = List.of("namespace", "class", "interface", "enum", "enumMember",
            "typeParameter", "parameter", "variable", "property", "method", "keyword");
    static final List<String> TOKEN_MODIFIERS = List.of("declaration", "static", "readonly", "deprecated", "async");
    static final SemanticTokensLegend LEGEND = new SemanticTokensLegend(TOKEN_TYPES, TOKEN_MODIFIERS);

    private static final Pattern PACKAGE_PREFIX = Pattern.compile("(?<![\\w.$])(?:[a-z_][\\w$]*\\.)+(?=[A-Z_])");
    private static final Pattern BLOCK_TAG = Pattern.compile("(?m)^@(\\w+)\\s*(.*)$");
    private static final Pattern INLINE_TAG = Pattern.compile("\\{@(?:code|link|linkplain|literal)\\s+([^}]*)}");

    private final ProjectRegistry projects;
    /** The text of an open document by normalized URI, or null. */
    private final Function<String, String> openText;

    LanguageFeatures(ProjectRegistry projects, Function<String, String> openText) {
        this.projects = projects;
        this.openText = openText;
    }

    private record Ctx(Project project, Analysis analysis, LineIndex index, int offset) {
    }

    private Ctx ctx(String uri, Position position) {
        Project project = projects.forFile(uri);
        Analysis analysis;
        try {
            analysis = project.analyze(uri);
        } catch (IllegalArgumentException e) {
            return null; // not a document of the project, or closed in the meantime
        }
        LineIndex index = new LineIndex(analysis.text());
        return new Ctx(project, analysis, index, index.offset(position.getLine() + 1, position.getCharacter() + 1));
    }

    static String simple(String type) {
        return PACKAGE_PREFIX.matcher(type).replaceAll("");
    }

    private static org.eclipse.lsp4j.Range range(LineIndex index, javaasync.compiler.ide.Range r) {
        return new org.eclipse.lsp4j.Range(index.position(r.start()), index.position(r.end()));
    }

    // --- hover

    Hover hover(String uri, Position position) {
        Ctx c = ctx(uri, position);
        if (c == null) {
            return null;
        }
        Optional<AwaitInfo> await = c.analysis().awaitAt(c.offset());
        if (await.isPresent()) {
            AwaitInfo a = await.get();
            return hover("**await**\n\n```java\n" + simple(a.operandType()) + " \u2192 " + simple(a.resultType())
                    + "\n```", range(c.index(), a.range()));
        }
        Optional<ElementInfo> element = c.analysis().elementAt(c.offset());
        if (element.isPresent()) {
            ElementInfo e = element.get();
            StringBuilder md = new StringBuilder("```java\n").append(simple(e.description())).append("\n```");
            if (e.ownerType().isPresent() && e.kind() != ElementKind.CLASS && e.kind() != ElementKind.INTERFACE
                    && e.kind() != ElementKind.ENUM && e.kind() != ElementKind.RECORD) {
                md.append("\n\nin `").append(simple(e.ownerType().get())).append('`');
            }
            e.doc().ifPresent(d -> md.append("\n\n---\n\n").append(markdown(d)));
            return hover(md.toString(), range(c.index(), e.range()));
        }
        Optional<TypeInfo> type = c.analysis().typeAt(c.offset());
        if (type.isPresent()) {
            return hover("```java\n" + simple(type.get().type()) + "\n```", range(c.index(), type.get().range()));
        }
        return null;
    }

    private static Hover hover(String markdown, org.eclipse.lsp4j.Range range) {
        return new Hover(new MarkupContent(MarkupKind.MARKDOWN, markdown), range);
    }

    static String markdown(String javadoc) {
        // javac keeps the space that follows the asterisk of each line.
        String text = javadoc.lines().map(l -> l.startsWith(" ") ? l.substring(1) : l)
                .collect(java.util.stream.Collectors.joining("\n"));
        text = INLINE_TAG.matcher(text).replaceAll("`$1`");
        return BLOCK_TAG.matcher(text).replaceAll(m -> "*@" + m.group(1) + "* " + m.group(2).replace("$", "\\$"));
    }

    // --- completion

    CompletionList complete(String uri, Position position) {
        Project project = projects.forFile(uri);
        Optional<Completions> result;
        LineIndex index;
        try {
            String text = textOf(JavaAsyncServer.normalizeKey(uri));
            if (text == null) {
                return new CompletionList(false, List.of());
            }
            index = new LineIndex(text);
            result = project.workspace().complete(uri,
                    index.offset(position.getLine() + 1, position.getCharacter() + 1));
        } catch (IllegalArgumentException e) {
            return new CompletionList(false, List.of());
        }
        if (result.isEmpty()) {
            return new CompletionList(false, List.of());
        }
        Completions completions = result.get();
        org.eclipse.lsp4j.Range replace = range(index, completions.replace());
        List<CompletionItem> items = new ArrayList<>();
        for (Completions.Candidate candidate : completions.candidates()) {
            items.add(item(candidate, replace, completions.afterDot()));
        }
        return new CompletionList(false, items);
    }

    private static CompletionItem item(Completions.Candidate c, org.eclipse.lsp4j.Range replace, boolean afterDot) {
        CompletionItem item = new CompletionItem(c.name());
        item.setKind(completionKind(c.kind()));
        item.setFilterText(c.name());
        String detail = simple(c.detail());
        item.setDetail(c.overloads() > 1 ? detail + " (+" + (c.overloads() - 1) + " overloads)" : detail);
        if (c.deprecated()) {
            item.setTags(List.of(CompletionItemTag.Deprecated));
        }
        String group = switch (c.kind()) {
            case PARAMETER, LOCAL_VARIABLE, EXCEPTION_PARAMETER, RESOURCE_VARIABLE, BINDING_VARIABLE -> "0";
            case FIELD, METHOD, ENUM_CONSTANT -> "1";
            case OTHER -> "3";
            default -> afterDot ? "1" : "2";
        };
        item.setSortText(group + c.name().toLowerCase());
        String newText = c.name();
        if (c.kind() == ElementKind.METHOD) {
            String escaped = c.name().replace("$", "\\$");
            newText = c.parameters().isEmpty() ? escaped + "()$0" : escaped + "($0)";
            item.setInsertTextFormat(InsertTextFormat.Snippet);
            if (!c.parameters().isEmpty()) {
                item.setCommand(new Command("Parameter hints", "editor.action.triggerParameterHints"));
            }
        } else if (c.kind() == ElementKind.OTHER && (c.name().equals("async") || c.name().equals("await"))) {
            newText = c.name() + " ";
        }
        item.setTextEdit(Either.forLeft(new TextEdit(replace, newText)));
        return item;
    }

    private static CompletionItemKind completionKind(ElementKind kind) {
        return switch (kind) {
            case METHOD -> CompletionItemKind.Method;
            case CONSTRUCTOR -> CompletionItemKind.Constructor;
            case FIELD -> CompletionItemKind.Field;
            case PARAMETER, LOCAL_VARIABLE, EXCEPTION_PARAMETER, RESOURCE_VARIABLE, BINDING_VARIABLE ->
                    CompletionItemKind.Variable;
            case CLASS, RECORD -> CompletionItemKind.Class;
            case INTERFACE, ANNOTATION_TYPE -> CompletionItemKind.Interface;
            case ENUM -> CompletionItemKind.Enum;
            case ENUM_CONSTANT -> CompletionItemKind.EnumMember;
            case PACKAGE -> CompletionItemKind.Module;
            case TYPE_PARAMETER -> CompletionItemKind.TypeParameter;
            default -> CompletionItemKind.Keyword;
        };
    }

    // --- signature help

    SignatureHelp signatureHelp(String uri, Position position) {
        Project project = projects.forFile(uri);
        try {
            String text = textOf(JavaAsyncServer.normalizeKey(uri));
            if (text == null) {
                return null;
            }
            LineIndex index = new LineIndex(text);
            Optional<Signatures> result = project.workspace().signatureHelp(uri,
                    index.offset(position.getLine() + 1, position.getCharacter() + 1));
            if (result.isEmpty()) {
                return null;
            }
            Signatures s = result.get();
            List<SignatureInformation> infos = new ArrayList<>();
            for (Signatures.Signature sig : s.signatures()) {
                SignatureInformation info = new SignatureInformation(simple(sig.label()));
                info.setParameters(sig.parameters().stream()
                        .map(p -> new ParameterInformation(simple(p))).toList());
                if (sig.doc() != null) {
                    info.setDocumentation(new MarkupContent(MarkupKind.MARKDOWN, markdown(sig.doc())));
                }
                infos.add(info);
            }
            return new SignatureHelp(infos, s.active(), s.activeParameter());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // --- definition

    List<Location> definition(String uri, Position position) {
        Ctx c = ctx(uri, position);
        if (c == null) {
            return List.of();
        }
        Optional<ElementInfo> element = element(c);
        if (element.isEmpty()) {
            return List.of();
        }
        ElementInfo e = element.get();
        if (e.declaration().isPresent()) {
            javaasync.compiler.ide.Location l = e.declaration().get();
            String text = textOf(l.uri());
            if (text == null) {
                return List.of();
            }
            return List.of(new Location(l.uri(), range(new LineIndex(text), l.range())));
        }
        Optional<JavaSources.Found> found = JavaSources.locate(c.project().javaSourceRoots(), e);
        if (found.isEmpty()) {
            return List.of();
        }
        JavaSources.Found f = found.get();
        LineIndex index = new LineIndex(f.text());
        return List.of(new Location(f.file().toUri().toString(),
                new org.eclipse.lsp4j.Range(index.position(f.start()), index.position(f.end()))));
    }

    /** The element named at the position or, when the cursor is right behind a name, before it. */
    private static Optional<ElementInfo> element(Ctx c) {
        Optional<ElementInfo> e = c.analysis().elementAt(c.offset());
        return e.isPresent() || c.offset() == 0 ? e : c.analysis().elementAt(c.offset() - 1);
    }

    private String textOf(String normalizedUri) {
        String open = openText.apply(normalizedUri);
        if (open != null) {
            return open;
        }
        Path path = JavaAsyncServer.pathOf(normalizedUri);
        try {
            return path == null ? null : Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    // --- outline, folding, highlights, tokens

    List<DocumentSymbol> documentSymbols(String uri) {
        Project project = projects.forFile(uri);
        try {
            Analysis analysis = project.analyze(uri);
            LineIndex index = new LineIndex(analysis.text());
            return analysis.symbols().stream().map(s -> symbol(index, s)).toList();
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    private static DocumentSymbol symbol(LineIndex index, DocSymbol s) {
        return new DocumentSymbol(s.name(), symbolKind(s.kind()), range(index, s.range()),
                range(index, s.selection()), simple(s.detail()),
                s.children().stream().map(c -> symbol(index, c)).toList());
    }

    private static SymbolKind symbolKind(ElementKind kind) {
        return switch (kind) {
            case CLASS, RECORD -> SymbolKind.Class;
            case INTERFACE, ANNOTATION_TYPE -> SymbolKind.Interface;
            case ENUM -> SymbolKind.Enum;
            case METHOD -> SymbolKind.Method;
            case CONSTRUCTOR -> SymbolKind.Constructor;
            case ENUM_CONSTANT -> SymbolKind.EnumMember;
            default -> SymbolKind.Field;
        };
    }

    List<FoldingRange> foldingRanges(String uri) {
        String text = textOf(JavaAsyncServer.normalizeKey(uri));
        return text == null ? List.of() : Folding.compute(text);
    }

    List<DocumentHighlight> highlights(String uri, Position position) {
        Ctx c = ctx(uri, position);
        if (c == null) {
            return List.of();
        }
        Optional<List<Reference>> refs = references(c);
        if (refs.isEmpty()) {
            return List.of();
        }
        return refs.get().stream().map(r -> new DocumentHighlight(range(c.index(), r.range()),
                r.declaration() ? DocumentHighlightKind.Write : DocumentHighlightKind.Read)).toList();
    }

    private static Optional<List<Reference>> references(Ctx c) {
        Optional<List<Reference>> refs = c.analysis().referencesAt(c.offset());
        return refs.isPresent() || c.offset() == 0 ? refs : c.analysis().referencesAt(c.offset() - 1);
    }

    SemanticTokens semanticTokens(String uri) {
        Project project = projects.forFile(uri);
        Analysis analysis;
        try {
            analysis = project.analyze(uri);
        } catch (IllegalArgumentException e) {
            return new SemanticTokens(List.of());
        }
        LineIndex index = new LineIndex(analysis.text());
        List<Integer> data = new ArrayList<>();
        int previousLine = 0;
        int previousStart = 0;
        for (SemanticToken t : analysis.semanticTokens()) {
            Position start = index.position(t.range().start());
            Position end = index.position(t.range().end());
            int type = TOKEN_TYPES.indexOf(t.type());
            if (type < 0 || start.getLine() != end.getLine()) {
                continue;
            }
            int bits = 0;
            for (String m : t.modifiers()) {
                int bit = TOKEN_MODIFIERS.indexOf(m);
                if (bit >= 0) {
                    bits |= 1 << bit;
                }
            }
            int deltaLine = start.getLine() - previousLine;
            int deltaStart = deltaLine == 0 ? start.getCharacter() - previousStart : start.getCharacter();
            data.add(deltaLine);
            data.add(deltaStart);
            data.add(end.getCharacter() - start.getCharacter());
            data.add(type);
            data.add(bits);
            previousLine = start.getLine();
            previousStart = start.getCharacter();
        }
        return new SemanticTokens(data);
    }

    // --- quick fixes

    List<CodeAction> codeActions(String uri, List<org.eclipse.lsp4j.Diagnostic> diagnostics) {
        Project project = projects.forFile(uri);
        try {
            Analysis analysis = project.analyze(uri);
            return new QuickFixes(uri, analysis.text(), analysis).fixes(diagnostics);
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    // --- rename

    private static final java.util.Set<ElementKind> RENAMEABLE = java.util.Set.of(ElementKind.PARAMETER,
            ElementKind.LOCAL_VARIABLE, ElementKind.EXCEPTION_PARAMETER, ElementKind.RESOURCE_VARIABLE,
            ElementKind.BINDING_VARIABLE);

    private static ResponseErrorException refuse(String message) {
        return new ResponseErrorException(new ResponseError(ResponseErrorCode.RequestFailed, message, null));
    }

    Either3<org.eclipse.lsp4j.Range, PrepareRenameResult, PrepareRenameDefaultBehavior> prepareRename(
            String uri, Position position) {
        Ctx c = ctx(uri, position);
        if (c == null) {
            throw refuse("The document is not available");
        }
        int offset = renameOffset(c);
        Optional<ElementInfo> element = c.analysis().elementAt(offset);
        if (element.isEmpty() || !RENAMEABLE.contains(element.get().kind())) {
            throw refuse("Only local variables and parameters can be renamed");
        }
        return Either3.forFirst(range(c.index(), element.get().range()));
    }

    WorkspaceEdit rename(String uri, Position position, String newName) {
        Ctx c = ctx(uri, position);
        if (c == null) {
            throw refuse("The document is not available");
        }
        int offset = renameOffset(c);
        Optional<ElementInfo> element = c.analysis().elementAt(offset);
        if (element.isEmpty() || !RENAMEABLE.contains(element.get().kind())) {
            throw refuse("Only local variables and parameters can be renamed");
        }
        if (!SourceVersion.isIdentifier(newName) || SourceVersion.isKeyword(newName) || newName.startsWith("$")
                || newName.equals("async") || newName.equals("await") || newName.equals("var")) {
            throw refuse("'" + newName + "' is not a valid name for a variable");
        }
        List<Reference> refs = c.analysis().referencesAt(offset)
                .orElseThrow(() -> refuse("Cannot find the uses of this name; the code around it has errors"));
        for (Reference r : refs) {
            Optional<ScopeInfo> scope = c.analysis().scopeAt(r.range().start());
            if (scope.isPresent() && scope.get().variables().stream().anyMatch(v -> v.name().equals(newName))) {
                throw refuse("'" + newName + "' is already declared where this variable is used");
            }
        }
        List<TextEdit> edits = refs.stream().map(r -> new TextEdit(range(c.index(), r.range()), newName)).toList();
        return new WorkspaceEdit(java.util.Map.of(uri, edits));
    }

    /** Rename may start with the cursor right behind the name. */
    private static int renameOffset(Ctx c) {
        return c.analysis().elementAt(c.offset()).isPresent() || c.offset() == 0 ? c.offset() : c.offset() - 1;
    }
}

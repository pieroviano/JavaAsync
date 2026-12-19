package javaasync.compiler.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.lang.model.element.ElementKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Completion, signature help, references, outline and tokens; positions are marked with {@code |} in the text. */
class EditorFeaturesTest {

    private static final String URI = "file:///proj/src/demo/Hello.jasync";

    private final Workspace workspace = new Workspace();

    @AfterEach
    void close() {
        workspace.close();
    }

    private record Marked(String text, int offset) {
        static Marked of(String marked) {
            int offset = marked.indexOf('|');
            assertTrue(offset >= 0, "no marker");
            return new Marked(marked.substring(0, offset) + marked.substring(offset + 1), offset);
        }
    }

    /** A class around {@code body}, which is the text of a method body and holds the marker. */
    private static String hello(String body) {
        return """
                package demo;

                import java.util.ArrayList;
                import java.util.List;
                import java.util.concurrent.CompletableFuture;

                public class Hello {
                    private int counter;
                    static final String NAME = "x";

                    public async CompletableFuture<String> greet(String name) {
                        String value = await load(name);
                        List<String> list = new ArrayList<>();
                %s
                        return value;
                    }

                    void plain(int n) {
                        %s
                    }

                    CompletableFuture<String> load(String s) {
                        return CompletableFuture.completedFuture(s);
                    }

                    int twice(int a, String b) {
                        return a * 2;
                    }

                    int twice(int a) {
                        return a * 2;
                    }
                }
                """.formatted(body, "");
    }

    private Marked open(String marked) {
        Marked m = Marked.of(marked);
        workspace.setDocument(URI, m.text());
        return m;
    }

    private Set<String> names(Completions c) {
        return c.candidates().stream().map(Completions.Candidate::name).collect(Collectors.toSet());
    }

    // --- completion

    @Test
    void membersAfterDotOfAString() {
        Marked m = open(hello("        value.|"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(c.afterDot());
        assertTrue(names(c).containsAll(Set.of("toUpperCase", "length", "trim")), names(c).toString());
        assertFalse(names(c).contains("value"));
    }

    @Test
    void membersAfterDotWithAPrefixAndFollowingCode() {
        Marked m = open(hello("        String s = list.ad|\n        int k = 1;"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertEquals("ad", c.prefix());
        Completions.Candidate add = c.candidates().stream().filter(x -> x.name().equals("add")).findFirst()
                .orElseThrow();
        assertEquals(ElementKind.METHOD, add.kind());
        assertEquals(2, add.overloads());
        assertTrue(c.candidates().stream().noneMatch(x -> x.name().equals("counter")));
    }

    @Test
    void membersAfterDotOfAnAwaitedExpression() {
        Marked m = open(hello("        (await load(name)).|"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).contains("toUpperCase"), names(c).toString());
    }

    @Test
    void staticMembersAfterATypeName() {
        Marked m = open(hello("        CompletableFuture.|"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).containsAll(Set.of("completedFuture", "supplyAsync")), names(c).toString());
        assertFalse(names(c).contains("thenApply"));
    }

    @Test
    void membersOfAnArray() {
        Marked m = open(hello("        String[] parts = value.split(\",\");\n        parts.|"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).contains("length"), names(c).toString());
    }

    @Test
    void scopeNamesInAnAsyncMethod() {
        Marked m = open(hello("        Str|"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertFalse(c.afterDot());
        assertTrue(names(c).containsAll(Set.of("String", "List", "CompletableFuture", "value", "list", "name",
                "counter", "load", "NAME", "await", "return")), names(c).toString());
        assertFalse(names(c).contains("async"));
    }

    @Test
    void awaitIsOnlyOfferedInAnAsyncBody() {
        Completions inAsync = workspace.complete(URI, open(hello("        |")).offset()).orElseThrow();
        assertTrue(names(inAsync).contains("await"));
        Marked m = open(hello("").replace("void plain(int n) {\n        ", "void plain(int n) {\n        |"));
        Completions inPlain = workspace.complete(URI, m.offset()).orElseThrow();
        assertFalse(names(inPlain).contains("await"));
        assertTrue(names(inPlain).contains("n"));
        assertFalse(names(inPlain).contains("value"));
    }

    @Test
    void asyncIsOfferedWhereMembersAreDeclared() {
        Marked m = open(hello("").replace("    CompletableFuture<String> load", "    |\n    CompletableFuture<String> load"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).contains("async"), names(c).toString());
        assertTrue(names(c).contains("private"));
        assertFalse(names(c).contains("await"));
    }

    @Test
    void localsDeclaredLaterAreNotOffered() {
        Marked m = open(hello("        |\n        String later = \"\";"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).contains("list"));
        assertFalse(names(c).contains("later"));
    }

    // --- signature help

    @Test
    void signatureHelpInACompleteCall() {
        Marked m = open(hello("        list.add(value|);"));
        Signatures s = workspace.signatureHelp(URI, m.offset()).orElseThrow();
        assertEquals(0, s.activeParameter());
        assertTrue(s.signatures().stream().anyMatch(x -> x.label().contains("add(")));
    }

    @Test
    void signatureHelpPicksTheResolvedOverloadAndTheArgument() {
        Marked m = open(hello("        int x = twice(1, |\"\");"));
        Signatures s = workspace.signatureHelp(URI, m.offset()).orElseThrow();
        assertEquals(2, s.signatures().size());
        assertEquals(1, s.activeParameter());
        assertEquals("int twice(int a, java.lang.String b)", s.signatures().get(s.active()).label());
        assertEquals(List.of("int a", "java.lang.String b"), s.signatures().get(s.active()).parameters());
    }

    @Test
    void signatureHelpInAnUnclosedCall() {
        Marked m = open(hello("        int x = twice(1, |\n        int y = 2;"));
        Signatures s = workspace.signatureHelp(URI, m.offset()).orElseThrow();
        assertEquals(1, s.activeParameter());
        assertEquals("int twice(int a, java.lang.String b)", s.signatures().get(s.active()).label());
    }

    @Test
    void signatureHelpOfAConstructor() {
        Marked m = open(hello("        List<String> copy = new ArrayList<>(|);"));
        Signatures s = workspace.signatureHelp(URI, m.offset()).orElseThrow();
        assertTrue(s.signatures().size() >= 3);
        assertTrue(s.signatures().stream().allMatch(x -> x.label().startsWith("ArrayList(")));
    }

    @Test
    void noSignatureHelpOutsideACall() {
        Marked m = open(hello("        int x = 1|;"));
        assertTrue(workspace.signatureHelp(URI, m.offset()).isEmpty());
    }

    // --- await

    @Test
    void awaitInfoGivesOperandAndResultTypes() {
        Marked m = open(hello("").replace("await load", "aw|ait load"));
        AwaitInfo a = workspace.analyze(URI).awaitAt(m.offset()).orElseThrow();
        assertEquals("java.util.concurrent.CompletableFuture<java.lang.String>", a.operandType());
        assertEquals("java.lang.String", a.resultType());
        assertEquals("await", m.text().substring(a.range().start(), a.range().end()));
        assertTrue(workspace.analyze(URI).awaitAt(m.text().indexOf("greet")).isEmpty());
    }

    @Test
    void onClauseIsAKeywordTokenAndHoversAsTheAwait() {
        Marked m = open(hello("        java.util.concurrent.Executor ex = Runnable::run;\n"
                + "        String again = await load(name) |on ex;"));
        Analysis a = workspace.analyze(URI);
        assertTrue(a.semanticTokens().stream().anyMatch(t -> t.type().equals("keyword")
                && t.range().start() == m.offset() && t.range().end() == m.offset() + 2));
        AwaitInfo info = a.awaitAt(m.offset()).orElseThrow();
        assertEquals("java.lang.String", info.resultType());
    }

    @Test
    void completionAfterOnOffersTheExecutorLocal() {
        Marked m = open(hello("        java.util.concurrent.Executor ex = Runnable::run;\n"
                + "        String again = await load(name) on e|;"));
        Completions c = workspace.complete(URI, m.offset()).orElseThrow();
        assertTrue(names(c).contains("ex"), names(c).toString());
    }

    // --- references

    @Test
    void referencesOfALocalAreInTheDeclarationScope() {
        Marked m = open(hello("        String other = val|ue;"));
        Analysis a = workspace.analyze(URI);
        List<Reference> refs = a.referencesAt(m.offset()).orElseThrow();
        assertEquals(3, refs.size());
        assertTrue(refs.get(0).declaration());
        assertTrue(refs.stream().allMatch(r -> a.text().substring(r.range().start(), r.range().end()).equals("value")));
        assertEquals(ElementKind.LOCAL_VARIABLE, a.kindAt(m.offset()).orElseThrow());
    }

    @Test
    void referencesOfAParameter() {
        Marked m = open(hello("").replace("greet(String name)", "greet(String na|me)"));
        Analysis a = workspace.analyze(URI);
        assertEquals(2, a.referencesAt(m.offset()).orElseThrow().size());
        assertEquals(ElementKind.PARAMETER, a.kindAt(m.offset()).orElseThrow());
    }

    // --- outline and tokens

    @Test
    void symbolsListTheDeclarationsWithAsyncMethodsComplete() {
        Marked m = open(hello("        |"));
        Analysis a = workspace.analyze(URI);
        List<DocSymbol> top = a.symbols();
        assertEquals(1, top.size());
        DocSymbol hello = top.get(0);
        assertEquals("Hello", hello.name());
        List<String> children = hello.children().stream().map(DocSymbol::name).toList();
        assertEquals(List.of("counter", "NAME", "greet", "plain", "load", "twice", "twice"), children);
        DocSymbol greet = hello.children().get(2);
        assertTrue(m.text().substring(greet.range().start(), greet.range().end()).startsWith("public async"));
        assertEquals("greet", m.text().substring(greet.selection().start(), greet.selection().end()));
        assertEquals(ElementKind.METHOD, greet.kind());
    }

    @Test
    void semanticTokensClassifyNamesAndAsyncKeywords() {
        Marked m = open(hello("        |"));
        Analysis a = workspace.analyze(URI);
        List<SemanticToken> tokens = a.semanticTokens();
        assertTrue(tokens.stream().anyMatch(t -> t.type().equals("keyword")
                && m.text().substring(t.range().start(), t.range().end()).equals("async")));
        assertTrue(tokens.stream().anyMatch(t -> t.type().equals("keyword")
                && m.text().substring(t.range().start(), t.range().end()).equals("await")));
        SemanticToken greet = tokens.stream()
                .filter(t -> m.text().substring(t.range().start(), t.range().end()).equals("greet")).findFirst()
                .orElseThrow();
        assertEquals("method", greet.type());
        assertTrue(greet.modifiers().containsAll(Set.of("declaration", "async")));
        SemanticToken load = tokens.stream().filter(t -> m.text().substring(t.range().start(), t.range().end())
                .equals("load") && !t.modifiers().contains("declaration")).findFirst().orElseThrow();
        assertEquals("method", load.type());
        assertFalse(load.modifiers().contains("async"));
        SemanticToken name = tokens.stream().filter(t -> t.type().equals("parameter")).findFirst().orElseThrow();
        assertEquals("name", m.text().substring(name.range().start(), name.range().end()));
        assertTrue(tokens.stream().anyMatch(t -> t.type().equals("property") && t.modifiers().contains("static")
                && t.modifiers().contains("readonly")));
        for (int i = 1; i < tokens.size(); i++) {
            assertTrue(tokens.get(i - 1).range().end() <= tokens.get(i).range().start());
        }
    }

    // --- method info

    @Test
    void methodInfoDescribesTheMethodAroundThePosition() {
        Marked m = open(hello("").replace("return a * 2;\n    }\n\n    int twice(int a) {", "return a |* 2;\n    }\n\n    int twice(int a) {"));
        MethodInfo info = workspace.analyze(URI).methodAt(m.offset()).orElseThrow();
        assertEquals("twice", info.name());
        assertFalse(info.async());
        assertFalse(info.bodyAsync());
        assertEquals("int", m.text().substring(info.returnType().orElseThrow().start(), info.returnType().orElseThrow().end()));
        Optional<MethodInfo> async = workspace.analyze(URI).methodAt(m.text().indexOf("await"));
        assertTrue(async.orElseThrow().async());
        assertTrue(async.orElseThrow().bodyAsync());
    }
}

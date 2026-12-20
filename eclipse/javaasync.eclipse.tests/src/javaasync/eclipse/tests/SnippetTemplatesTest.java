package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import javaasync.eclipse.JasyncTemplateProcessor;
import javaasync.eclipse.SnippetTemplates;
import org.eclipse.jface.text.Document;
import org.eclipse.jface.text.templates.DocumentTemplateContext;
import org.eclipse.jface.text.templates.Template;
import org.eclipse.jface.text.templates.TemplateBuffer;
import org.junit.Test;

public class SnippetTemplatesTest {

    private static Template template(String name) {
        return SnippetTemplates.load().stream().filter(t -> t.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    public void convertsTheSnippetSyntax() {
        assertEquals("${public} async CompletableFuture<${String}> ${name}(${javaasync_empty_4:javaasync_empty}) {\n\t${cursor}\n}",
                SnippetTemplates.convert("${1:public} async CompletableFuture<${2:String}> ${3:name}(${4}) {\n\t$0\n}"));
        assertEquals("${a} ${a}", SnippetTemplates.convert("${1:a} $1"));
        assertEquals("${a} ${a_2}", SnippetTemplates.convert("${1:a} ${2:a}"));
        assertEquals("${yes}", SnippetTemplates.convert("${1|yes,no|}"));
        assertEquals("a$$b", SnippetTemplates.convert("a$b"));
    }

    @Test
    public void everySnippetOfTheVsCodeExtensionIsATemplate() {
        Set<String> names = SnippetTemplates.load().stream().map(Template::getName).collect(Collectors.toSet());
        assertEquals(Set.of("asyncm", "awaitv", "asyncvoid", "awaittry"), names);
    }

    @Test
    public void everyTemplateEvaluatesAgainstTheContextType() throws Exception {
        for (Template t : SnippetTemplates.load()) {
            TemplateBuffer buffer = new DocumentTemplateContext(JasyncTemplateProcessor.contextType(), new Document(""), 0, 0)
                    .evaluate(t);
            assertTrue(t.getName(), buffer.getString().length() > 0);
            assertTrue(t.getName() + ": " + buffer.getString(), !buffer.getString().contains("$"));
        }
    }

    @Test
    public void aTemplateKeepsItsDefaultsAndLeavesEmptyPlaceholdersEmpty() throws Exception {
        TemplateBuffer buffer = new DocumentTemplateContext(JasyncTemplateProcessor.contextType(), new Document(""), 0, 0)
                .evaluate(template("asyncm"));
        assertEquals("public async CompletableFuture<String> name() {\n\t\n}", buffer.getString());
    }

    @Test
    public void laterLinesTakeTheIndentOfTheLineWhereTheTemplateGoes() throws Exception {
        Document document = new Document("class A {\n    \n}");
        int offset = "class A {\n    ".length();
        TemplateBuffer buffer = new JasyncTemplateProcessor.IndentingContext(JasyncTemplateProcessor.contextType(),
                document, offset, 0).evaluate(template("awaittry"));
        List<String> lines = buffer.getString().lines().toList();
        assertEquals("try {", lines.get(0));
        assertEquals("    \tvar result = await expression;", lines.get(1));
        assertEquals("    }", lines.get(lines.size() - 1).substring(0, 5));
    }
}

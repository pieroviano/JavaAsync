package javaasync.eclipse.tests;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.content.IContentType;
import org.eclipse.tm4e.core.grammar.IGrammar;
import org.eclipse.tm4e.core.grammar.IToken;
import org.eclipse.tm4e.registry.TMEclipseRegistryPlugin;
import org.junit.BeforeClass;
import org.junit.Test;

/** The TextMate grammar of the VS Code extension, loaded by TM4E for the content type. */
public class GrammarTest {

    private static IGrammar grammar;

    @BeforeClass
    public static void load() {
        IContentType type = Platform.getContentTypeManager().getContentType("javaasync.eclipse.jasync");
        grammar = TMEclipseRegistryPlugin.getGrammarRegistryManager().getGrammarFor(type);
    }

    /** The scopes of the token that holds {@code word}, or the empty list. */
    private static List<String> scopes(String line, String word) {
        for (IToken token : grammar.tokenizeLine(line).getTokens()) {
            int end = Math.min(token.getEndIndex(), line.length());
            if (line.substring(token.getStartIndex(), end).trim().equals(word)) {
                return new ArrayList<>(token.getScopes());
            }
        }
        return List.of();
    }

    @Test
    public void theContentTypeHasTheJavaAsyncGrammar() {
        assertNotNull(grammar);
        assertTrue(grammar.getScopeName().startsWith("source.jasync"));
    }

    @Test
    public void asyncInAMethodDeclarationIsAModifier() {
        List<String> scopes = scopes("public async CompletableFuture<String> f()", "async");
        assertTrue(scopes.toString(), scopes.contains("storage.modifier.async.jasync"));
    }

    @Test
    public void awaitIsAControlKeyword() {
        List<String> scopes = scopes("await x", "await");
        assertTrue(scopes.toString(), scopes.contains("keyword.control.await.jasync"));
    }

    @Test
    public void asyncLambdaWithAnOptionToken() {
        List<String> scopes = scopes("async (cancellable) x -> x", "async");
        assertTrue(scopes.toString(), scopes.contains("storage.modifier.async.jasync"));
    }

    /** The injection selector must match the root scope that TM4E qualifies with the bundle. */
    @Test
    public void javaIsStillColoredAroundTheInjectedKeywords() {
        List<String> scopes = scopes("public async CompletableFuture<String> f()", "public");
        assertTrue(scopes.toString(), scopes.stream().anyMatch(s -> s.endsWith(".java")));
    }

    @Test
    public void theInjectionDoesNotApplyInsideStringsAndComments() {
        assertTrue(scopes("String s = \"await x\";", "await x").stream().noneMatch(s -> s.contains("await.jasync")));
        assertTrue(scopes("// await x", "// await x").stream().noneMatch(s -> s.contains("await.jasync")));
    }
}

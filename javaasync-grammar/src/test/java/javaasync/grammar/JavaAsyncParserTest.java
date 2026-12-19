package javaasync.grammar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import javaasync.grammar.JavaAsyncParser.AwaitExpressionContext;
import javaasync.grammar.JavaAsyncParser.BinaryOperatorExpressionContext;
import javaasync.grammar.JavaAsyncParser.ClassBodyDeclarationContext;
import javaasync.grammar.JavaAsyncParser.MemberReferenceExpressionContext;
import javaasync.grammar.JavaAsyncParser.MethodCallExpressionContext;
import javaasync.grammar.JavaAsyncParser.PrimaryExpressionContext;
import org.junit.jupiter.api.Test;

class JavaAsyncParserTest {

    private static String inClass(String members) {
        return "import java.util.concurrent.CompletableFuture;\nclass C {\n" + members + "\n}\n";
    }

    @Test
    void parsesAsyncMethodWithAwaits() {
        Parsing p = Parsing.parseClean(inClass("""
                public async CompletableFuture<String> getDataAsync() {
                    String data = await downloadAsync();
                    await processAsync(data);
                    return data;
                }
                """));

        ClassBodyDeclarationContext member = p.find(ClassBodyDeclarationContext.class).get(0);
        assertTrue(JavaAsyncParserBase.hasAsyncModifier(member.modifier()));
        assertEquals(2, p.find(AwaitExpressionContext.class).size());
    }

    @Test
    void awaitIsAnIdentifierOutsideAsyncMethods() {
        Parsing p = Parsing.parseClean(inClass("""
                int await = 1;
                void await(int x) { }
                void m() {
                    int await = 2;
                    await(await);
                    this.await(3);
                    await: for (;;) { break await; }
                }
                """));

        assertTrue(p.find(AwaitExpressionContext.class).isEmpty());
        assertEquals(2, p.find(MethodCallExpressionContext.class).size()
                + p.find(MemberReferenceExpressionContext.class).size());
    }

    @Test
    void awaitIsAnIdentifierInParametersOfAsyncMethods() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Void> m(CompletableFuture<Void> await) { }
                """));

        assertTrue(p.find(AwaitExpressionContext.class).isEmpty());
    }

    @Test
    void parenthesizedAwaitInsideAsyncMethodIsTheOperator() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Void> m() { await(f()); }
                """));

        assertEquals(1, p.find(AwaitExpressionContext.class).size());
        assertTrue(p.find(MethodCallExpressionContext.class).stream()
                .noneMatch(c -> c.methodCall().identifier() != null
                        && c.methodCall().identifier().getText().equals("await")));
    }

    @Test
    void awaitBindsLooserThanMemberAccess() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Void> m() { await a.b().c(); }
                """));

        AwaitExpressionContext await = p.find(AwaitExpressionContext.class).get(0);
        assertInstanceOf(MemberReferenceExpressionContext.class, await.expression());
        assertEquals("a.b().c()", await.expression().getText());
    }

    @Test
    void awaitBindsTighterThanBinaryOperators() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Integer> m() { return await f() + 1; }
                """));

        BinaryOperatorExpressionContext plus = p.find(BinaryOperatorExpressionContext.class).get(0);
        assertInstanceOf(AwaitExpressionContext.class, plus.expression(0));
        assertEquals("1", plus.expression(1).getText());
    }

    @Test
    void anonymousClassInsideAsyncMethodIsNotAsync() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Void> m() {
                    Runnable r = new Runnable() {
                        public void run() { int await = 1; await(await); }
                    };
                }
                """));

        assertTrue(p.find(AwaitExpressionContext.class).isEmpty());
    }

    @Test
    void lambdaInsideAsyncMethodParsesAwaitForSemanticDiagnostics() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Void> m() { Runnable r = () -> await f(); }
                """));

        assertEquals(1, p.find(AwaitExpressionContext.class).size());
    }

    @Test
    void onClauseBindsAtUnaryPrecedence() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Integer> m(Executor pool) { return await f() on pool + 1; }
                """));

        var on = p.find(JavaAsyncParser.AwaitOnExpressionContext.class);
        assertEquals(1, on.size());
        assertEquals("awaitf()onpool", on.get(0).getText());
        assertEquals("pool", on.get(0).expression(1).getText());
        assertTrue(on.get(0).expression(0) instanceof AwaitExpressionContext);
        assertEquals(1, p.find(JavaAsyncParser.BinaryOperatorExpressionContext.class).size());
    }

    @Test
    void onIsAnIdentifierEverywhereElse() {
        Parsing.parseClean(inClass("""
                int on = 1;
                int m(int on) { return on + on; }
                async CompletableFuture<Integer> n() { int on = await f(); return on + on; }
                """));
    }

    @Test
    void awaitStatementOutsideAsyncMethodIsASyntaxError() {
        Parsing p = Parsing.parse(inClass("""
                CompletableFuture<Void> m() { await f(); }
                """));

        assertFalse(p.errors.isEmpty());
    }

    @Test
    void asyncIsAnIdentifierWhereNotAModifier() {
        Parsing p = Parsing.parseClean(inClass("""
                int async;
                void async() { int async = 1; async++; this.async(); }
                """));

        List<ClassBodyDeclarationContext> members = p.find(ClassBodyDeclarationContext.class);
        assertTrue(members.stream().noneMatch(m -> JavaAsyncParserBase.hasAsyncModifier(m.modifier())));
    }

    @Test
    void parsesAsyncMethodsInInterfacesEnumsRecordsAndGenerics() {
        Parsing p = Parsing.parseClean("""
                import java.util.concurrent.CompletableFuture;
                interface I {
                    async default CompletableFuture<Void> m() { await f(); }
                    default async CompletableFuture<Void> n() { await f(); }
                    static async <T> CompletableFuture<T> o() { return await f(); }
                }
                enum E { A; async CompletableFuture<Void> m() { await f(); } }
                record R(int x) { async CompletableFuture<Void> m() { await f(); } }
                class G { public static async <T> CompletableFuture<T> m(T t) { return await f(t); } }
                """);

        assertEquals(6, p.find(AwaitExpressionContext.class).size());
    }

    @Test
    void plainPrimaryExpressionsAreUnaffected() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Integer> m(int x) { return x; }
                """));

        assertFalse(p.find(PrimaryExpressionContext.class).isEmpty());
    }

    @Test
    void typePatternsAreParsedAsPatterns() {
        Parsing p = Parsing.parseClean(inClass("""
                boolean m(Object o) {
                    java.util.Map.Entry<String, Integer> e = null;
                    return o instanceof String s && !s.isEmpty() || o instanceof java.util.List<?> l && l.isEmpty()
                            || o instanceof Number;
                }
                """));

        List<JavaAsyncParser.InstanceOfOperatorExpressionContext> tests =
                p.find(JavaAsyncParser.InstanceOfOperatorExpressionContext.class);
        assertEquals(3, tests.size());
        assertEquals("s", tests.get(0).pattern().variableDeclarators().getText());
        assertEquals("l", tests.get(1).pattern().variableDeclarators().getText());
        assertEquals("Number", tests.get(2).typeType().getText());
    }

    @Test
    void forAwaitIsParsedInAsyncBodies() {
        Parsing p = Parsing.parseClean(inClass("""
                async CompletableFuture<Void> m(java.util.concurrent.Flow.Publisher<String> src) {
                    for (await String s : src) { }
                    for (await var v : src) { }
                    for (await final String f : await open()) { }
                    for (await String a : src) { for (await String b : src) { } }
                    for (String plain : java.util.List.of("x")) { }
                    for (await open(); ; ) { break; }
                }
                java.util.concurrent.Flow.Publisher<String> open() { return null; }
                """));

        List<JavaAsyncParser.EnhancedForControlContext> loops = p.find(JavaAsyncParser.EnhancedForControlContext.class);
        assertEquals(6, loops.size());
        assertEquals(5, loops.stream().filter(l -> l.AWAIT() != null).count());
    }

    @Test
    void forAwaitIsASyntaxErrorOutsideAsyncBodies() {
        Parsing p = Parsing.parse(inClass("""
                void m(java.util.concurrent.Flow.Publisher<String> src) {
                    for (await String s : src) { }
                }
                """));

        assertFalse(p.errors.isEmpty());
    }

    @Test
    void awaitStaysAnIdentifierInForLoopsOutsideAsyncBodies() {
        Parsing p = Parsing.parseClean(inClass("""
                void m(int[] values) {
                    for (int await : values) { }
                    for (int i = 0; i < 1; i++) { int await = i; }
                }
                """));

        assertTrue(p.find(AwaitExpressionContext.class).isEmpty());
    }

    @Test
    void parsesYieldReturnAsAStreamStatementNotAsASwitchYield() {
        Parsing p = Parsing.parseClean(inClass("""
                async java.util.concurrent.Flow.Publisher<Integer> m(int n) {
                    yield return 1;
                    for (int i = 0; i < n; i++) {
                        yield return i + await f();
                    }
                    int k = switch (n) { case 1 -> 5; default -> { yield 6; } };
                    return;
                }
                """));

        assertEquals(2, p.find(JavaAsyncParser.YieldReturnContext.class).size());
    }

    @Test
    void asyncCancellableBeforeTheParametersOfALambdaIsTheOption() {
        for (String lambda : List.of("async(cancellable) x -> x", "async(cancellable) (a, b) -> a",
                "async(cancellable) () -> 1", "async(cancellable) (String s) -> s", "async ( cancellable ) x -> x")) {
            Parsing p = Parsing.parseClean(inClass("Object f() { return " + lambda + "; }"));
            var lambdas = p.find(JavaAsyncParser.LambdaExpressionContext.class);
            assertEquals(1, lambdas.size(), lambda);
            assertTrue(lambdas.get(0).ASYNC() != null, lambda);
            assertEquals("cancellable", lambdas.get(0).asyncOption().identifier().getText(), lambda);
        }
    }

    @Test
    void asyncInParenthesesThenArrowIsALambdaWithAParameter() {
        Parsing p = Parsing.parseClean(inClass("Object f() { return async (cancellable) -> cancellable; }"));
        var lambda = p.find(JavaAsyncParser.LambdaExpressionContext.class).get(0);
        assertTrue(lambda.ASYNC() != null);
        assertEquals(null, lambda.asyncOption());
        assertEquals("(cancellable)", lambda.lambdaParameters().getText());
    }
}

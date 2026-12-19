package javaasync.compiler.analysis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javaasync.compiler.Diagnostic;
import javaasync.compiler.DiagnosticCode;
import javaasync.compiler.parse.ParsedUnit;
import javaasync.grammar.JavaAsyncParser;
import javaasync.grammar.JavaAsyncParser.ClassBodyDeclarationContext;
import javaasync.grammar.JavaAsyncParser.InterfaceBodyDeclarationContext;
import javaasync.grammar.JavaAsyncParser.MethodBodyContext;
import javaasync.grammar.JavaAsyncParser.ModifierContext;
import javaasync.grammar.JavaAsyncParser.TypeTypeOrVoidContext;
import javaasync.grammar.JavaAsyncParserBase;
import javaasync.grammar.JavaAsyncParserBaseListener;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.RuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.ParseTreeWalker;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * Checks the async/await rules that need no type information: where {@code async} may appear, the declared
 * return type, {@code return} statements and {@code await} contexts. Rules that need resolved types, such as
 * whether an awaited expression is a {@code CompletionStage}, belong to the later type-attribution step.
 */
public final class AsyncValidator extends JavaAsyncParserBaseListener {

    private static final Set<String> FUTURE_NAMES =
            Set.of("CompletableFuture", "java.util.concurrent.CompletableFuture",
                    "CompletionStage", "java.util.concurrent.CompletionStage");
    private static final Set<String> PUBLISHER_NAMES =
            Set.of("Flow.Publisher", "java.util.concurrent.Flow.Publisher");
    private static final Set<String> VOID_NAMES = Set.of("Void", "java.lang.Void");

    /** The result of validation: the async methods found, and any diagnostics. */
    public record Result(List<AsyncMethod> methods, List<Diagnostic> diagnostics) {
    }

    /** An async method while its returns and awaits are being collected. */
    private record Draft(ParserRuleContext declaration, List<Token> asyncModifiers, Token name,
                         ParserRuleContext parameters, ParserRuleContext body, String resultType,
                         boolean voidResult, List<JavaAsyncParser.StatementContext> returns,
                         List<JavaAsyncParser.AwaitExpressionContext> awaits, boolean cancellable,
                         List<JavaAsyncParser.EnhancedForControlContext> awaitLoops, boolean stream,
                         List<JavaAsyncParser.YieldReturnContext> yieldReturns) {

        AsyncMethod build() {
            return new AsyncMethod(declaration, asyncModifiers, name, parameters, resultType, effectiveVoid(), body,
                    returns, awaits, cancellable, awaitLoops, stream || isLambda() && !yieldReturns.isEmpty(),
                    yieldReturns);
        }

        private boolean isLambda() {
            return declaration instanceof JavaAsyncParser.LambdaExpressionContext;
        }

        /**
         * A lambda is void-style, and its desugared body ends with {@code return Await.done()}, if it is a block
         * without a {@code return} that has a value, and does not end with a {@code throw}.
         */
        private boolean effectiveVoid() {
            if (!(declaration instanceof JavaAsyncParser.LambdaExpressionContext)) {
                return voidResult;
            }
            if (!(body instanceof JavaAsyncParser.LambdaBodyContext l) || l.block() == null) {
                return false;
            }
            if (returns.stream().anyMatch(r -> !r.expression().isEmpty())) {
                return false;
            }
            List<JavaAsyncParser.BlockStatementContext> statements = l.block().blockStatement();
            return statements.isEmpty() || statements.get(statements.size() - 1).statement() == null
                    || !cannotCompleteNormally(statements.get(statements.size() - 1).statement());
        }

        /**
         * A {@code throw}, or an endless loop with no {@code break} in it, also at the end of a block: javac accepts
         * such a body for a lambda that returns a value, so no {@code return} may follow it.
         */
        private static boolean cannotCompleteNormally(JavaAsyncParser.StatementContext s) {
            if (s.THROW() != null) {
                return true;
            }
            if (s.block() != null) {
                List<JavaAsyncParser.BlockStatementContext> inner = s.block().blockStatement();
                return !inner.isEmpty() && inner.get(inner.size() - 1).statement() != null
                        && cannotCompleteNormally(inner.get(inner.size() - 1).statement());
            }
            boolean endless = false;
            if (s.WHILE() != null && s.DO() == null) {
                endless = "true".equals(s.expression(0).getText());
            } else if (s.FOR() != null) {
                JavaAsyncParser.ForControlContext c = s.forControl();
                endless = c.enhancedForControl() == null
                        && (c.expression() == null || "true".equals(c.expression().getText()));
            }
            return endless && !containsBreak(s);
        }

        private static boolean containsBreak(org.antlr.v4.runtime.tree.ParseTree t) {
            if (t instanceof JavaAsyncParser.StatementContext st && st.BREAK() != null) {
                return true;
            }
            for (int i = 0; i < t.getChildCount(); i++) {
                if (containsBreak(t.getChild(i))) {
                    return true;
                }
            }
            return false;
        }
    }

    @Override
    public void enterLambdaExpression(JavaAsyncParser.LambdaExpressionContext ctx) {
        if (ctx.ASYNC() == null || ctx.lambdaBody() == null || ctx.lambdaParameters() == null
                || ctx.lambdaBody().getStart() == null) {
            return;
        }
        Token async = ctx.ASYNC().getSymbol();
        boolean cancellable = false;
        if (ctx.asyncOption() != null) {
            if (ctx.asyncOption().identifier().getText().equals("cancellable")) {
                cancellable = true;
            } else {
                error(DiagnosticCode.ASYNC_UNKNOWN_OPTION, ctx.asyncOption().identifier().getStart(),
                        "'" + ctx.asyncOption().identifier().getText() + "' is not an option of 'async'; the only one"
                                + " is 'cancellable', as in 'async(cancellable)'");
            }
        }
        checkReservedIdentifiers(ctx.lambdaParameters().getStart(), ctx.lambdaBody().getStop());
        Draft draft = new Draft(ctx, List.of(async), async, ctx.lambdaParameters(), ctx.lambdaBody(), null, false,
                new ArrayList<>(), new ArrayList<>(), cancellable, new ArrayList<>(), false, new ArrayList<>());
        methods.add(draft);
        methodsByBody.put(ctx.lambdaBody(), draft);
    }

    private final ParsedUnit unit;
    private final List<Draft> methods = new ArrayList<>();
    private final Map<ParserRuleContext, Draft> methodsByBody = new IdentityHashMap<>();
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    /** Bodies of async methods that were rejected: a {@code yield return} in them is not reported again. */
    private final Set<ParserRuleContext> rejectedBodies = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    private AsyncValidator(ParsedUnit unit) {
        this.unit = unit;
    }

    public static Result validate(ParsedUnit unit) {
        AsyncValidator v = new AsyncValidator(unit);
        new ParseTreeWalker().walk(v, unit.tree());
        v.checkStreamLambdas();
        return new Result(v.methods.stream().map(Draft::build).toList(), List.copyOf(v.diagnostics));
    }

    /** A lambda with a {@code yield return} is a stream lambda: it cannot return a value. */
    private void checkStreamLambdas() {
        for (Draft d : methods) {
            if (d.isLambda() && !d.yieldReturns().isEmpty()) {
                for (JavaAsyncParser.StatementContext r : d.returns()) {
                    if (!r.expression().isEmpty()) {
                        error(DiagnosticCode.RETURN_VALUE_IN_VOID_ASYNC, r.RETURN().getSymbol(),
                                "cannot return a value from an async lambda that emits items with 'yield return':"
                                        + " it returns a Flow.Publisher; end the stream with 'return;'");
                    }
                }
            }
        }
    }

    /** The parts of a method declaration shared by the class and interface forms of the grammar. */
    private record MethodParts(TypeTypeOrVoidContext returnType, Token name,
                               JavaAsyncParser.FormalParametersContext parameters, TerminalNode throwsKeyword,
                               MethodBodyContext body) {
    }

    @Override
    public void enterClassOrInterfaceModifier(JavaAsyncParser.ClassOrInterfaceModifierContext ctx) {
        if (ctx.ASYNC() != null && methodParts(ownerOf(ctx)) == null) {
            error(DiagnosticCode.ASYNC_NOT_ON_METHOD, ctx.ASYNC().getSymbol(),
                    "'async' is only allowed on method declarations");
        }
    }

    @Override
    public void enterClassBodyDeclaration(ClassBodyDeclarationContext ctx) {
        checkMember(ctx, ctx.modifier());
    }

    @Override
    public void enterInterfaceBodyDeclaration(InterfaceBodyDeclarationContext ctx) {
        checkMember(ctx, ctx.modifier());
    }

    private void checkMember(ParserRuleContext member, List<ModifierContext> modifiers) {
        // Sorted by position: interface methods also take 'async' after 'default' (interfaceMethodModifier).
        List<Token> asyncTokens = new ArrayList<>(interfaceMethodAsyncTokens(member));
        Token synchronizedToken = null;
        for (ModifierContext m : modifiers) {
            if (m.classOrInterfaceModifier() != null && m.classOrInterfaceModifier().ASYNC() != null) {
                asyncTokens.add(m.classOrInterfaceModifier().ASYNC().getSymbol());
            }
            if (m.SYNCHRONIZED() != null) {
                synchronizedToken = m.SYNCHRONIZED().getSymbol();
            }
        }
        asyncTokens.sort(Comparator.comparingInt(Token::getTokenIndex));
        MethodParts method = methodParts(member);
        if (asyncTokens.isEmpty() || method == null) {
            return; // non-methods are reported by enterClassOrInterfaceModifier
        }
        boolean cancellable = false;
        for (Token async : asyncTokens) {
            JavaAsyncParser.AsyncOptionContext option = AsyncMethod.optionOf(member, async);
            if (option == null) {
                continue;
            }
            if (option.identifier().getText().equals("cancellable")) {
                cancellable = true;
            } else {
                error(DiagnosticCode.ASYNC_UNKNOWN_OPTION, option.identifier().getStart(),
                        "'" + option.identifier().getText() + "' is not an option of 'async'; the only one is"
                                + " 'cancellable', as in 'async(cancellable)'");
            }
        }
        for (Token repeated : asyncTokens.subList(1, asyncTokens.size())) {
            error(DiagnosticCode.ASYNC_REPEATED, repeated, "repeated modifier 'async'");
        }
        if (synchronizedToken != null) {
            error(DiagnosticCode.ASYNC_SYNCHRONIZED, synchronizedToken,
                    "an async method cannot be synchronized: the lock would be released at the first await");
        }
        if (method.body() == null || method.body().block() == null) {
            error(DiagnosticCode.ASYNC_WITHOUT_BODY, method.name(),
                    "async method '" + method.name().getText() + "' must have a body");
            if (method.body() == null) {
                return; // nothing more to check without a body
            }
        }
        checkReservedIdentifiers(method.parameters().getStart(), method.body().getStop());
        if (method.throwsKeyword() != null) {
            error(DiagnosticCode.ASYNC_THROWS_CLAUSE, method.throwsKeyword().getSymbol(),
                    "an async method reports exceptions through its returned future and cannot declare 'throws'");
        }
        JavaAsyncParser.TypeTypeContext item = itemType(method.returnType());
        if (item != null) {
            if (cancellable) {
                error(DiagnosticCode.CANCELLABLE_ON_STREAM, asyncTokens.get(0),
                        "an async method that returns a Flow.Publisher cannot be declared 'async(cancellable)': the"
                                + " subscription's cancel() already stops it");
            }
            Draft draft = new Draft(member, asyncTokens, method.name(), method.parameters(), method.body(),
                    sourceText(item), true, new ArrayList<>(), new ArrayList<>(), false, new ArrayList<>(), true,
                    new ArrayList<>());
            methods.add(draft);
            methodsByBody.put(method.body(), draft);
            return;
        }
        JavaAsyncParser.TypeTypeContext result = futureResultType(method.returnType());
        if (result == null) {
            rejectedBodies.add(method.body());
            error(DiagnosticCode.ASYNC_INVALID_RETURN_TYPE, method.returnType().getStart(),
                    "async method '" + method.name().getText()
                            + "' must return CompletableFuture<T>, CompletionStage<T> or Flow.Publisher<T> with a"
                            + " non-wildcard type argument, found '" + sourceText(method.returnType()) + "'");
            return;
        }
        boolean voidResult = VOID_NAMES.contains(textWithout(result, JavaAsyncParser.AnnotationContext.class));
        Draft draft = new Draft(member, asyncTokens, method.name(), method.parameters(), method.body(),
                sourceText(result), voidResult, new ArrayList<>(), new ArrayList<>(), cancellable,
                new ArrayList<>(), false, new ArrayList<>());
        methods.add(draft);
        methodsByBody.put(method.body(), draft);
    }

    /** The innermost async body of {@code all} that contains {@code m}, or null. */
    public static AsyncMethod enclosingBody(AsyncMethod m, List<AsyncMethod> all) {
        int start = m.declaration().getStart().getStartIndex();
        AsyncMethod innermost = null;
        for (AsyncMethod other : all) {
            if (other != m && other.body().getStart() != null && other.body().getStop() != null
                    && other.body().getStart().getStartIndex() <= start
                    && start < other.body().getStop().getStopIndex()
                    && (innermost == null
                            || other.body().getStart().getStartIndex() > innermost.body().getStart().getStartIndex())) {
                innermost = other;
            }
        }
        return innermost;
    }

    /** Names starting with '$' would collide with the state machine's names (and are meant for generated code). */
    private void checkReservedIdentifiers(Token first, Token last) {
        if (first == null || last == null) {
            return;
        }
        int from = first.getTokenIndex();
        int to = last.getTokenIndex();
        for (Token t : unit.tokens().get(from, to)) {
            if (t.getType() == JavaAsyncParser.IDENTIFIER && t.getText().startsWith("$")) {
                error(DiagnosticCode.RESERVED_IDENTIFIER, t,
                        "identifiers starting with '$' are reserved for generated code in async methods");
            }
        }
    }

    @Override
    public void enterStatement(JavaAsyncParser.StatementContext ctx) {
        if (ctx.RETURN() == null) {
            return;
        }
        Draft method = methodsByBody.get(enclosingMethodBody(ctx));
        if (method == null) {
            return;
        }
        method.returns().add(ctx);
        if (method.declaration() instanceof JavaAsyncParser.LambdaExpressionContext) {
            return; // the result type is inferred: javac checks the returns of a lambda
        }
        boolean hasValue = !ctx.expression().isEmpty();
        if (method.stream() && hasValue) {
            error(DiagnosticCode.RETURN_VALUE_IN_VOID_ASYNC, ctx.RETURN().getSymbol(),
                    "cannot return a value from async method '" + method.name().getText()
                            + "', which returns a Flow.Publisher: emit an item with 'yield return e;', end the stream"
                            + " with 'return;'");
        } else if (method.voidResult() && hasValue) {
            error(DiagnosticCode.RETURN_VALUE_IN_VOID_ASYNC, ctx.RETURN().getSymbol(),
                    "cannot return a value from async method '" + method.name().getText()
                            + "', whose result type is Void");
        } else if (!method.voidResult() && !hasValue) {
            error(DiagnosticCode.RETURN_WITHOUT_VALUE, ctx.RETURN().getSymbol(),
                    "async method '" + method.name().getText() + "' must return a value of type "
                            + method.resultType());
        }
    }

    @Override
    public void enterYieldReturn(JavaAsyncParser.YieldReturnContext ctx) {
        ParserRuleContext body = enclosingMethodBody(ctx);
        Draft method = methodsByBody.get(body);
        if (method != null && (method.stream() || method.isLambda())) {
            for (RuleContext c = ctx.parent; c != null && c != body; c = c.parent) {
                if (c instanceof JavaAsyncParser.StatementContext s && s.SYNCHRONIZED() != null) {
                    error(DiagnosticCode.AWAIT_IN_SYNCHRONIZED, ctx.YIELD().getSymbol(),
                            "'yield return' cannot be used inside a synchronized block");
                    return;
                }
            }
            method.yieldReturns().add(ctx);
        } else if (method != null || body == null || !rejectedBodies.contains(body)) {
            error(DiagnosticCode.YIELD_RETURN_OUTSIDE_STREAM, ctx.YIELD().getSymbol(),
                    "'yield return' can only be used in the body of an async method that returns Flow.Publisher<T>");
        }
    }

    @Override
    public void enterAwaitExpression(JavaAsyncParser.AwaitExpressionContext ctx) {
        Draft method = awaitingBody(ctx, ctx.AWAIT().getSymbol());
        if (method != null) {
            method.awaits().add(ctx);
        }
    }

    @Override
    public void enterEnhancedForControl(JavaAsyncParser.EnhancedForControlContext ctx) {
        if (ctx.AWAIT() == null) {
            return;
        }
        Draft method = awaitingBody(ctx, ctx.AWAIT().getSymbol());
        if (method != null) {
            method.awaitLoops().add(ctx);
        }
    }

    /** The async body that the {@code await} token belongs to; null, with an error reported, where it cannot be used. */
    private Draft awaitingBody(ParserRuleContext ctx, Token await) {
        RuleContext c = ctx.parent;
        for (; c != null && !(c instanceof MethodBodyContext); c = c.parent) {
            if (c instanceof JavaAsyncParser.LambdaBodyContext) {
                if (methodsByBody.containsKey(c)) {
                    break; // the body of an async lambda
                }
                error(DiagnosticCode.AWAIT_IN_LAMBDA, await,
                        "'await' cannot be used inside an ordinary lambda expression; declare the lambda 'async',"
                                + " as in 'async x -> ...'");
                return null;
            }
            if (c instanceof JavaAsyncParser.StatementContext s && s.SYNCHRONIZED() != null) {
                error(DiagnosticCode.AWAIT_IN_SYNCHRONIZED, await,
                        "'await' cannot be used inside a synchronized block");
                return null;
            }
        }
        return methodsByBody.get(c);
    }

    @Override
    public void enterAwaitOnExpression(JavaAsyncParser.AwaitOnExpressionContext ctx) {
        if (!(ctx.expression(0) instanceof JavaAsyncParser.AwaitExpressionContext)
                || !JavaAsyncParserBase.isInAsyncMethodBody(ctx)) {
            boolean prefixed = ctx.expression(0) instanceof JavaAsyncParser.UnaryOperatorExpressionContext u
                    && u.expression() instanceof JavaAsyncParser.AwaitExpressionContext;
            error(DiagnosticCode.ON_WITHOUT_AWAIT, ctx.ON().getSymbol(), prefixed
                    ? "'on' after a prefix operator applies to the whole operator expression: parenthesize the await,"
                            + " for example -(await e on x)"
                    : "'on' is only valid directly after the operand of an 'await', to name the executor to resume on");
        }
    }

    private static List<Token> interfaceMethodAsyncTokens(ParserRuleContext member) {
        if (!(member instanceof InterfaceBodyDeclarationContext i) || i.interfaceMemberDeclaration() == null) {
            return List.of();
        }
        JavaAsyncParser.InterfaceMemberDeclarationContext m = i.interfaceMemberDeclaration();
        List<JavaAsyncParser.InterfaceMethodModifierContext> modifiers = m.interfaceMethodDeclaration() != null
                ? m.interfaceMethodDeclaration().interfaceMethodModifier()
                : m.genericInterfaceMethodDeclaration() != null
                        ? m.genericInterfaceMethodDeclaration().interfaceMethodModifier() : List.of();
        return modifiers.stream()
                .filter(mod -> mod.ASYNC() != null)
                .map(mod -> mod.ASYNC().getSymbol())
                .toList();
    }

    /** The declaration that a modifier belongs to. */
    private static ParserRuleContext ownerOf(JavaAsyncParser.ClassOrInterfaceModifierContext modifier) {
        ParserRuleContext parent = modifier.getParent();
        return parent instanceof ModifierContext ? parent.getParent() : parent;
    }

    private static MethodParts methodParts(ParserRuleContext member) {
        if (member instanceof ClassBodyDeclarationContext c && c.memberDeclaration() != null) {
            JavaAsyncParser.MemberDeclarationContext m = c.memberDeclaration();
            JavaAsyncParser.MethodDeclarationContext d = m.methodDeclaration() != null
                    ? m.methodDeclaration()
                    : m.genericMethodDeclaration() != null ? m.genericMethodDeclaration().methodDeclaration() : null;
            return d == null || d.identifier() == null || d.formalParameters() == null || d.typeTypeOrVoid() == null
                    ? null
                    : new MethodParts(d.typeTypeOrVoid(), d.identifier().getStart(), d.formalParameters(),
                            d.THROWS(), d.methodBody());
        }
        if (member instanceof InterfaceBodyDeclarationContext i && i.interfaceMemberDeclaration() != null) {
            JavaAsyncParser.InterfaceMemberDeclarationContext m = i.interfaceMemberDeclaration();
            JavaAsyncParser.InterfaceCommonBodyDeclarationContext d = m.interfaceMethodDeclaration() != null
                    ? m.interfaceMethodDeclaration().interfaceCommonBodyDeclaration()
                    : m.genericInterfaceMethodDeclaration() != null
                            ? m.genericInterfaceMethodDeclaration().interfaceCommonBodyDeclaration() : null;
            return d == null || d.identifier() == null || d.formalParameters() == null || d.typeTypeOrVoid() == null
                    ? null
                    : new MethodParts(d.typeTypeOrVoid(), d.identifier().getStart(), d.formalParameters(),
                            d.THROWS(), d.methodBody());
        }
        return null;
    }

    /**
     * The {@code T} of a {@code Flow.Publisher<T>} return type, or null. The simple name {@code Publisher} counts
     * only if the file imports {@code java.util.concurrent.Flow.Publisher}.
     */
    private JavaAsyncParser.TypeTypeContext itemType(TypeTypeOrVoidContext returnType) {
        Set<String> names = PUBLISHER_NAMES;
        if (importsPublisher()) {
            names = Set.of("Flow.Publisher", "java.util.concurrent.Flow.Publisher", "Publisher");
        }
        return typeArgumentOf(returnType, names);
    }

    private boolean importsPublisher() {
        for (JavaAsyncParser.ImportDeclarationContext i : unit.tree().importDeclaration()) {
            if (i.STATIC() != null) {
                continue;
            }
            String name = i.qualifiedName().getText();
            boolean wildcard = i.getText().contains(".*");
            if (!wildcard && name.equals("java.util.concurrent.Flow.Publisher")
                    || wildcard && name.equals("java.util.concurrent.Flow")) {
                return true;
            }
        }
        return false;
    }

    /** The {@code T} of a {@code CompletableFuture<T>} or {@code CompletionStage<T>} return type, or null if the type is anything else. */
    private static JavaAsyncParser.TypeTypeContext futureResultType(TypeTypeOrVoidContext returnType) {
        return typeArgumentOf(returnType, FUTURE_NAMES);
    }

    private static JavaAsyncParser.TypeTypeContext typeArgumentOf(TypeTypeOrVoidContext returnType,
                                                                  Set<String> typeNames) {
        JavaAsyncParser.TypeTypeContext type = returnType.typeType();
        if (type == null || type.classOrInterfaceType() == null || !type.LBRACK().isEmpty()) {
            return null;
        }
        JavaAsyncParser.ClassTypeContext classType = type.classOrInterfaceType().classType();
        String name = textWithout(classType, JavaAsyncParser.AnnotationContext.class,
                JavaAsyncParser.TypeArgumentsContext.class);
        List<JavaAsyncParser.TypeArgumentsContext> typeArguments = classType.typeArguments();
        ParseTree last = classType.getChild(classType.getChildCount() - 1);
        if (!typeNames.contains(name) || typeArguments.size() != 1 || last != typeArguments.get(0)) {
            return null;
        }
        List<JavaAsyncParser.TypeArgumentContext> arguments = typeArguments.get(0).typeArgument();
        if (arguments.size() != 1 || arguments.get(0).QUESTION() != null) {
            return null;
        }
        return arguments.get(0).typeType();
    }

    /** The method body that a statement belongs to directly, or null (lambda, constructor, initializer...). */
    private ParserRuleContext enclosingMethodBody(ParserRuleContext ctx) {
        for (RuleContext c = ctx.parent; c != null; c = c.parent) {
            if (c instanceof MethodBodyContext body) {
                return body;
            }
            if (c instanceof JavaAsyncParser.LambdaBodyContext lambda && methodsByBody.containsKey(lambda)) {
                return lambda;
            }
            if (c instanceof JavaAsyncParser.LambdaBodyContext
                    || c instanceof ClassBodyDeclarationContext
                    || c instanceof InterfaceBodyDeclarationContext
                    || c instanceof JavaAsyncParser.CompactConstructorDeclarationContext) {
                return null;
            }
        }
        return null;
    }

    /** The concatenated token text of {@code tree}, skipping subtrees of the given types. */
    @SafeVarargs
    private static String textWithout(ParseTree tree, Class<? extends ParseTree>... skipped) {
        StringBuilder sb = new StringBuilder();
        appendText(tree, sb, skipped);
        return sb.toString();
    }

    private static void appendText(ParseTree tree, StringBuilder sb, Class<? extends ParseTree>[] skipped) {
        for (Class<? extends ParseTree> s : skipped) {
            if (s.isInstance(tree)) {
                return;
            }
        }
        if (tree instanceof TerminalNode t) {
            sb.append(t.getText());
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            appendText(tree.getChild(i), sb, skipped);
        }
    }

    /** The source text of {@code ctx} as written, including whitespace and comments. */
    private String sourceText(ParserRuleContext ctx) {
        return unit.tokens().getText(ctx.getStart(), ctx.getStop());
    }

    private void error(DiagnosticCode code, Token at, String message) {
        diagnostics.add(Diagnostic.error(code, unit.source().name(), at.getLine(),
                at.getCharPositionInLine() + 1, message));
    }
}

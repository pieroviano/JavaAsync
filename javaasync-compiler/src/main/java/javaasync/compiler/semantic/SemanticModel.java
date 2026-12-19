package javaasync.compiler.semantic;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.element.ElementKind;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;

/**
 * What javac resolved in the async methods of one file, keyed by positions in the original source. Types are
 * Java source text; empty when the type cannot be written in source (e.g. an anonymous class).
 */
public final class SemanticModel {

    /**
     * A parameter or local variable (including catch parameters, resources and pattern bindings); {@code constant}
     * for a constant variable (JLS 4.12.4).
     */
    public record Variable(int id, String name, Optional<String> type, ElementKind kind, int declarationOffset,
                           boolean constant) {
    }

    /** The {@code T} of the {@code CompletableFuture<T>} an async lambda returns, and whether it is {@code Void}. */
    public record LambdaResult(Optional<String> type, boolean isVoid) {
    }

    private final Map<Integer, Optional<String>> awaitTypes;
    private final Map<Integer, Variable> declarations;
    private final Map<Integer, Variable> references;
    private final Map<Long, Optional<String>> expressionTypes;
    private final Set<Long> typeNames;
    private final Map<Long, Optional<String>> iterableElementTypes;
    private final Set<Long> constantNames;
    private final Map<Integer, LambdaResult> lambdaResults;

    SemanticModel(Map<Integer, Optional<String>> awaitTypes, Map<Integer, Variable> declarations,
                  Map<Integer, Variable> references, Map<Long, Optional<String>> expressionTypes, Set<Long> typeNames,
                  Map<Long, Optional<String>> iterableElementTypes, Set<Long> constantNames,
                  Map<Integer, LambdaResult> lambdaResults) {
        this.awaitTypes = awaitTypes;
        this.declarations = declarations;
        this.references = references;
        this.expressionTypes = expressionTypes;
        this.typeNames = typeNames;
        this.iterableElementTypes = iterableElementTypes;
        this.constantNames = constantNames;
        this.lambdaResults = lambdaResults;
    }

    static long range(int start, int end) {
        return ((long) start << 32) | (end & 0xffffffffL);
    }

    private static long range(ParserRuleContext ctx) {
        return range(ctx.getStart().getStartIndex(), ctx.getStop().getStopIndex() + 1);
    }

    /** The result type {@code T} of an await expression. */
    public Optional<String> awaitType(Token awaitToken) {
        Optional<String> type = awaitTypes.get(awaitToken.getStartIndex());
        if (type == null) {
            throw new IllegalStateException("No type for await at line " + awaitToken.getLine());
        }
        return type;
    }

    /** The result type of the async lambda whose {@code async} token is given. */
    public LambdaResult lambdaResult(Token async) {
        LambdaResult result = lambdaResults.get(async.getStartIndex());
        if (result == null) {
            throw new IllegalStateException("No result type for the async lambda at line " + async.getLine());
        }
        return result;
    }

    /** The variable declared by a name token, or null. */
    public Variable declaration(Token name) {
        return declarations.get(name.getStartIndex());
    }

    /** The local variable or parameter an identifier refers to, or null. */
    public Variable reference(Token identifier) {
        return references.get(identifier.getStartIndex());
    }

    /** Positions of all references to the variable. */
    public List<Integer> referenceOffsets(Variable variable) {
        return references.entrySet().stream().filter(e -> e.getValue().id() == variable.id())
                .map(Map.Entry::getKey).sorted().toList();
    }

    public Collection<Variable> declaredVariables() {
        return declarations.values();
    }

    /** The static type of an expression; null if javac reported no expression with exactly this extent. */
    public Optional<String> expressionType(ParserRuleContext expression) {
        return expressionTypes.get(range(expression));
    }

    /** Whether the expression names a type or package rather than a value. */
    public boolean isTypeName(ParserRuleContext expression) {
        return typeNames.contains(range(expression));
    }

    /** Whether the expression is a simple or qualified name of a constant variable, such as a static final field. */
    public boolean isConstantName(ParserRuleContext expression) {
        return constantNames.contains(range(expression));
    }

    /** For the expression of an enhanced for over an {@code Iterable<E>}: {@code E}. Null for arrays. */
    public Optional<String> iterableElementType(ParserRuleContext expression) {
        return iterableElementTypes.get(range(expression));
    }
}

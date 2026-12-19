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
                           boolean constant, Kept kept) {
    }

    /**
     * How to keep a value whose type cannot be written in source (JA9005): {@code type}, the nearest type that can,
     * for the field that holds it; {@code cast}, if not null, the type to cast it back to where it is read (an
     * intersection type, written {@code A & B}).
     */
    public record Kept(String type, String cast) {
    }

    /** A local class that is renamed: {@code id} tells the classes apart, {@code name} is the new simple name. */
    public record TypeRename(int id, String name) {
    }

    /**
     * The {@code T} of the {@code CompletableFuture<T>} an async lambda returns, and whether it is {@code Void}; for a
     * lambda that returns a {@code Flow.Publisher<T>} ({@code stream}), the item type {@code T}.
     */
    public record LambdaResult(Optional<String> type, boolean isVoid, boolean stream) {
    }

    private final Map<Integer, Optional<String>> awaitTypes;
    private final Map<Integer, Variable> declarations;
    private final Map<Integer, Variable> references;
    private final Map<Long, Optional<String>> expressionTypes;
    private final Set<Long> typeNames;
    private final Map<Long, Optional<String>> iterableElementTypes;
    private final Set<Long> constantNames;
    private final Map<Integer, LambdaResult> lambdaResults;
    private final Map<Integer, Kept> awaitKept;
    private final Map<Long, Kept> expressionKept;
    private final Set<Long> unreachableReceivers;
    private final Map<Integer, TypeRename> typeRenames;

    SemanticModel(Map<Integer, Optional<String>> awaitTypes, Map<Integer, Variable> declarations,
                  Map<Integer, Variable> references, Map<Long, Optional<String>> expressionTypes, Set<Long> typeNames,
                  Map<Long, Optional<String>> iterableElementTypes, Set<Long> constantNames,
                  Map<Integer, LambdaResult> lambdaResults, Map<Integer, Kept> awaitKept,
                  Map<Long, Kept> expressionKept, Set<Long> unreachableReceivers,
                  Map<Integer, TypeRename> typeRenames) {
        this.typeRenames = typeRenames;
        this.awaitKept = awaitKept;
        this.expressionKept = expressionKept;
        this.unreachableReceivers = unreachableReceivers;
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

    /** How to keep the result of an await whose type cannot be written; null if it can, or if nothing keeps it. */
    public Kept awaitKept(Token awaitToken) {
        return awaitKept.get(awaitToken.getStartIndex());
    }

    /** How to keep the value of an expression whose type cannot be written; null if it can, or if nothing keeps it. */
    public Kept expressionKept(ParserRuleContext expression) {
        return expressionKept.get(range(expression));
    }

    /**
     * Whether a member of a type that cannot be written is selected from this expression, and is not a member of the
     * nearest type that can: a copy kept as that type has no such member.
     */
    public boolean isUnreachableReceiver(ParserRuleContext expression) {
        return unreachableReceivers.contains(range(expression));
    }

    /** Like {@link #isUnreachableReceiver(ParserRuleContext)}, for a variable referenced by this identifier. */
    public boolean isUnreachableReceiver(Token identifier) {
        return unreachableReceivers.contains(range(identifier.getStartIndex(), identifier.getStopIndex() + 1));
    }

    /**
     * The new name of a local class, if it must have one when it is moved to the top of its async body, because
     * another type there has the same simple name: for the token that declares it and for every identifier that javac
     * resolved to it. Null for any other token.
     */
    public TypeRename typeRename(Token identifier) {
        return typeRenames.get(identifier.getStartIndex());
    }

    /** For the expression of an enhanced for over an {@code Iterable<E>}: {@code E}. Null for arrays. */
    public Optional<String> iterableElementType(ParserRuleContext expression) {
        return iterableElementTypes.get(range(expression));
    }
}

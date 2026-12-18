package javaasync.compiler.semantic;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javaasync.grammar.JavaAsyncParser;
import org.antlr.v4.runtime.Token;

/**
 * What javac resolved about the async methods of one file, keyed by positions in the original source.
 * Types are Java source text; empty when the type cannot be written in source (e.g. an anonymous class).
 */
public final class SemanticModel {

    private final Map<Integer, Optional<String>> awaitTypes;
    private final Set<Integer> hoistedReferences;
    private final Map<Integer, Map<String, Optional<String>>> variableTypes;

    SemanticModel(Map<Integer, Optional<String>> awaitTypes, Set<Integer> hoistedReferences,
                  Map<Integer, Map<String, Optional<String>>> variableTypes) {
        this.awaitTypes = awaitTypes;
        this.hoistedReferences = hoistedReferences;
        this.variableTypes = variableTypes;
    }

    /** The result type {@code T} of an await expression. */
    public Optional<String> awaitType(Token awaitToken) {
        Optional<String> type = awaitTypes.get(awaitToken.getStartIndex());
        if (type == null) {
            throw new IllegalStateException("No type for await at " + awaitToken.getLine() + ":"
                    + awaitToken.getCharPositionInLine());
        }
        return type;
    }

    /**
     * Whether an identifier refers to a parameter of an async method or to a local variable declared directly in
     * its body: the variables that the state machine keeps in fields.
     */
    public boolean isHoistedReference(Token identifier) {
        return hoistedReferences.contains(identifier.getStartIndex());
    }

    /** The type of a parameter or of a local variable declared directly in the body of an async method. */
    public Optional<String> variableType(JavaAsyncParser.MethodBodyContext body, String name) {
        Map<String, Optional<String>> types = variableTypes.get(body.getStart().getStartIndex());
        Optional<String> type = types == null ? null : types.get(name);
        if (type == null) {
            throw new IllegalStateException("No type for variable " + name);
        }
        return type;
    }
}

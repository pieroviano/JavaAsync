package javaasync.compiler.ide;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.lang.model.element.ElementKind;

/**
 * The names visible at a position, as javac's {@code Trees.getScope} reports them.
 *
 * @param enclosingClass  the qualified name of the innermost class
 * @param enclosingMethod the name of the method, if the position is in one
 * @param variables       locals and parameters, innermost scope first
 * @param members         fields, methods and member types of the enclosing classes, including inherited ones that
 *                        are accessible
 */
public record ScopeInfo(Optional<String> enclosingClass, Optional<String> enclosingMethod, List<Variable> variables,
                        List<Member> members) {

    public record Variable(String name, String type, ElementKind kind) {
    }

    /** {@code type} is the type of a field, the return type of a method, or the qualified name of a type. */
    public record Member(String name, ElementKind kind, String type) {
    }

    public ScopeInfo {
        Objects.requireNonNull(enclosingClass);
        Objects.requireNonNull(enclosingMethod);
        variables = List.copyOf(variables);
        members = List.copyOf(members);
    }
}

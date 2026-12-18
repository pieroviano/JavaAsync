package javaasync.compiler.ide;

import java.util.Objects;
import java.util.Optional;
import javax.lang.model.element.ElementKind;

/**
 * The declaration that a name in a document refers to.
 *
 * @param name        the simple name
 * @param kind        what kind of element it is
 * @param description a one-line description in Java syntax, e.g. {@code java.lang.String name} or
 *                    {@code int length()}
 * @param type        the type of a variable, field or parameter; the return type of a method
 * @param range       the name in the document
 * @param declaration where the element is declared, if in a {@code .jasync} document of the workspace
 */
public record ElementInfo(String name, ElementKind kind, String description, Optional<String> type, Range range,
                          Optional<Location> declaration) {

    public ElementInfo {
        Objects.requireNonNull(name);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(description);
        Objects.requireNonNull(type);
        Objects.requireNonNull(range);
        Objects.requireNonNull(declaration);
    }
}

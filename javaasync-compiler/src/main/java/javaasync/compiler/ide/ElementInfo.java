package javaasync.compiler.ide;

import java.util.Objects;
import java.util.Optional;
import javax.lang.model.element.ElementKind;

/**
 * The declaration that a name in a document refers to.
 *
 * @param name           the simple name
 * @param kind           what kind of element it is
 * @param description    a one-line description in Java syntax, e.g. {@code java.lang.String name} or
 *                       {@code int length()}
 * @param type           the type of a variable, field or parameter; the return type of a method
 * @param range          the name in the document
 * @param declaration    where the element is declared, if in a {@code .jasync} document of the workspace
 * @param doc            the Javadoc comment, for elements declared in source (not in class files)
 * @param ownerType      the qualified name of the type that declares the element, or of the element itself if it
 *                       is a type; empty for locals
 * @param topLevelType   the qualified name of the outermost type of {@code ownerType}
 * @param parameterCount the number of parameters of a method or constructor, else -1
 */
public record ElementInfo(String name, ElementKind kind, String description, Optional<String> type, Range range,
                          Optional<Location> declaration, Optional<String> doc, Optional<String> ownerType,
                          Optional<String> topLevelType, int parameterCount) {

    public ElementInfo {
        Objects.requireNonNull(name);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(description);
        Objects.requireNonNull(type);
        Objects.requireNonNull(range);
        Objects.requireNonNull(declaration);
        Objects.requireNonNull(doc);
        Objects.requireNonNull(ownerType);
        Objects.requireNonNull(topLevelType);
    }

    public ElementInfo(String name, ElementKind kind, String description, Optional<String> type, Range range,
                       Optional<Location> declaration) {
        this(name, kind, description, type, range, declaration, Optional.empty(), Optional.empty(),
                Optional.empty(), -1);
    }
}

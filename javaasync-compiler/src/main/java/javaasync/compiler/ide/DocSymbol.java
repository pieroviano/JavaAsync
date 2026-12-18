package javaasync.compiler.ide;

import java.util.List;
import javax.lang.model.element.ElementKind;

/**
 * A declaration of a document, for the outline.
 *
 * @param range     the whole declaration
 * @param selection the name
 */
public record DocSymbol(String name, String detail, ElementKind kind, Range range, Range selection,
                        List<DocSymbol> children) {
    public DocSymbol {
        children = List.copyOf(children);
    }
}

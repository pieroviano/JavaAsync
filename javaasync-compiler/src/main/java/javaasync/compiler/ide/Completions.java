package javaasync.compiler.ide;

import java.util.List;
import java.util.Objects;
import javax.lang.model.element.ElementKind;

/**
 * What can be typed at a position.
 *
 * @param replace    the word at the position (the part typed so far and the rest of the identifier)
 * @param prefix     the part of the word before the position
 * @param afterDot   true if the candidates are members of the expression before a dot
 * @param candidates the candidates, unfiltered by the prefix
 */
public record Completions(Range replace, String prefix, boolean afterDot, List<Candidate> candidates) {

    /**
     * One thing that can be typed.
     *
     * @param kind       the kind of element; {@link ElementKind#OTHER} for a keyword
     * @param type       the type of a field or variable, the return type of a method, the qualified name of a type
     * @param detail     a one-line description in Java syntax
     * @param parameters the parameter names of a method
     * @param overloads  how many methods of this name are folded into this candidate
     */
    public record Candidate(String name, ElementKind kind, String type, String detail, List<String> parameters,
                            boolean isStatic, boolean deprecated, int overloads) {
        public Candidate {
            Objects.requireNonNull(name);
            Objects.requireNonNull(kind);
            parameters = List.copyOf(parameters);
        }
    }

    public Completions {
        Objects.requireNonNull(replace);
        candidates = List.copyOf(candidates);
    }
}

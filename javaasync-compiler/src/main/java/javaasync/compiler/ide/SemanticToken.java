package javaasync.compiler.ide;

import java.util.Set;

/**
 * A name or keyword with its meaning, for semantic highlighting. {@code type} and {@code modifiers} use the names
 * of the Language Server Protocol: {@code class}, {@code interface}, {@code enum}, {@code enumMember},
 * {@code typeParameter}, {@code parameter}, {@code variable}, {@code property}, {@code method}, {@code namespace},
 * {@code keyword}; modifiers {@code declaration}, {@code static}, {@code readonly}, {@code deprecated} and
 * {@code async} (a method that is declared {@code async}).
 */
public record SemanticToken(Range range, String type, Set<String> modifiers) {
    public SemanticToken {
        modifiers = Set.copyOf(modifiers);
    }
}

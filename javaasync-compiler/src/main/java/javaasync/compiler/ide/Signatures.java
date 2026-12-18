package javaasync.compiler.ide;

import java.util.List;

/**
 * The signatures of the method or constructor that a call at a position refers to.
 *
 * @param signatures      all overloads that have the name
 * @param active          the index of the one the call resolves to, or the best match
 * @param activeParameter the index of the argument at the position
 */
public record Signatures(List<Signature> signatures, int active, int activeParameter) {

    /** {@code label} is the whole signature; {@code parameters} are slices of it, e.g. {@code String name}. */
    public record Signature(String label, List<String> parameters, String doc) {
        public Signature {
            parameters = List.copyOf(parameters);
        }
    }

    public Signatures {
        signatures = List.copyOf(signatures);
    }
}

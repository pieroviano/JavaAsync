package javaasync.compiler.ide;

import java.util.Objects;
import javaasync.compiler.Diagnostic;

/** A diagnostic with the range it applies to, for editors, which underline ranges rather than points. */
public record Problem(Diagnostic diagnostic, Range range) {

    public Problem {
        Objects.requireNonNull(diagnostic);
        Objects.requireNonNull(range);
    }
}

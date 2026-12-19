package javaasync.compiler;

/** Stable identifiers for diagnostics, so tests and users can refer to them. See docs/language-spec.md. */
public enum DiagnosticCode {
    SYNTAX("JA0001"),
    /** An error reported by javac while attributing the source. */
    JAVA("JA0002"),
    /** A failure of JavaAsync itself while handling the input: a bug to report. */
    INTERNAL("JA0003"),

    ASYNC_NOT_ON_METHOD("JA1001"),
    ASYNC_REPEATED("JA1002"),
    ASYNC_WITHOUT_BODY("JA1003"),
    ASYNC_INVALID_RETURN_TYPE("JA1004"),
    ASYNC_THROWS_CLAUSE("JA1005"),
    ASYNC_SYNCHRONIZED("JA1006"),
    RETURN_VALUE_IN_VOID_ASYNC("JA1007"),
    RETURN_WITHOUT_VALUE("JA1008"),
    AWAIT_IN_LAMBDA("JA1009"),
    AWAIT_IN_SYNCHRONIZED("JA1010"),
    RESERVED_IDENTIFIER("JA1011"),
    ON_WITHOUT_AWAIT("JA1012"),
    ASYNC_LAMBDA_TARGET("JA1013"),
    ASYNC_UNKNOWN_OPTION("JA1014"),
    // JA1015 (async(cancellable) on a lambda) is retired: the form is supported.
    FOR_AWAIT_SOURCE("JA1016"),
    YIELD_RETURN_OUTSIDE_STREAM("JA1017"),
    CANCELLABLE_ON_STREAM("JA1018"),
    /** An async lambda with an expression body whose target returns a {@code Flow.Publisher}. */
    EXPRESSION_BODY_STREAM("JA1019"),

    // JA9xxx: restrictions of the current implementation, to be lifted by later phases.
    // JA9002 and JA9003 were restrictions of the straight-line transformation; they are no longer reported.
    AWAIT_UNSUPPORTED("JA9001"),
    LOCAL_TYPE_IN_ASYNC("JA9004"),
    TYPE_NOT_DENOTABLE("JA9005"),
    PATTERN_BINDING_ACROSS_AWAIT("JA9006"),
    CAPTURE_AFTER_ASSIGNMENT("JA9007");

    private final String id;

    DiagnosticCode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }
}

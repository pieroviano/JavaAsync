package javaasync.compiler;

/** Stable identifiers for diagnostics, so tests and users can refer to them. See docs/language-spec.md. */
public enum DiagnosticCode {
    SYNTAX("JA0001"),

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

    NOT_IMPLEMENTED("JA9001");

    private final String id;

    DiagnosticCode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }
}

package javaasync.compiler;

import java.util.Objects;

/**
 * A message about a source file. Line and column are 1-based; formatted like javac:
 * {@code Example.jasync:3:9: error: JA1005: message}.
 */
public record Diagnostic(Severity severity, DiagnosticCode code, String source, int line, int column, String message) {

    public enum Severity { ERROR, WARNING }

    public Diagnostic {
        Objects.requireNonNull(severity);
        Objects.requireNonNull(code);
        Objects.requireNonNull(source);
        Objects.requireNonNull(message);
    }

    public static Diagnostic error(DiagnosticCode code, String source, int line, int column, String message) {
        return new Diagnostic(Severity.ERROR, code, source, line, column, message);
    }

    public boolean isError() {
        return severity == Severity.ERROR;
    }

    /** One JSON object with the keys source, line, column, severity, code and message. */
    public String toJson() {
        StringBuilder sb = new StringBuilder("{\"source\":");
        Json.quote(sb, source).append(",\"line\":").append(line).append(",\"column\":").append(column);
        sb.append(",\"severity\":\"").append(severity.name().toLowerCase()).append("\",\"code\":\"")
                .append(code.id()).append("\",\"message\":");
        return Json.quote(sb, message).append('}').toString();
    }

    @Override
    public String toString() {
        return source + ":" + line + ":" + column + ": " + severity.name().toLowerCase() + ": "
                + code.id() + ": " + message;
    }
}

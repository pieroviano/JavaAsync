package javaasync.compiler;

import java.util.Objects;

/**
 * An input compilation unit.
 *
 * @param name name used in diagnostics, normally the file path as given by the user
 * @param text the source text
 */
public record SourceFile(String name, String text) {

    public SourceFile {
        Objects.requireNonNull(name);
        Objects.requireNonNull(text);
    }

    /** The file name without directories and extension, e.g. {@code Example} for {@code src/Example.jasync}. */
    public String baseName() {
        String n = name.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1);
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }
}

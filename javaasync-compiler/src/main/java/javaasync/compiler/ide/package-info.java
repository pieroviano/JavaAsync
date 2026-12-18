/**
 * The compiler as an editor uses it: a {@link javaasync.compiler.ide.Workspace} of documents, analysis of
 * incomplete code with questions about positions, and generation of Java with a source map.
 *
 * <p>This package is the stable surface for tools. The types it uses from {@code javaasync.compiler}
 * ({@code Diagnostic}, {@code SourceMap}) are stable too; the other packages are internal.
 */
package javaasync.compiler.ide;

package javaasync.lsp;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment;

/** The messages of the JavaAsync server that the Language Server Protocol does not have. All names start with {@code javaasync/}. */
@JsonSegment("javaasync")
public interface Protocol {

    /** {@code javaasync/configure}: the projects of the workspace. Replaces the configuration of those roots. */
    record ConfigureParams(List<ProjectConfig> projects) {
    }

    /** A position by 0-based line, in a document. */
    record LineParams(String uri, int line) {
    }

    /** The answer to a position question; lines are 0-based. {@code lines} are all matching lines (a statement can span several generated lines); {@code line} is the first. */
    record LineLocation(String uri, int line, List<Integer> lines) {
        public LineLocation(String uri, int line) {
            this(uri, line, List.of(line));
        }
    }

    /** What {@code javaasync/generateAll} did. */
    record GenerateAllResult(int generated, int failed, List<String> failedUris) {
    }

    /** What {@code javaasync/injectSmap} did: how many class files got a new SMAP. */
    record InjectSmapResult(int classes) {
    }

    @JsonNotification
    void configure(ConfigureParams params);

    /** {@code javaasync/generateAll}: generates the Java of every document of every project that has no errors. */
    @JsonRequest
    CompletableFuture<GenerateAllResult> generateAll();

    /** {@code javaasync/generatedLocation}: the line of the generated file for a line of a {@code .jasync} file; null if there is none. */
    @JsonRequest
    CompletableFuture<LineLocation> generatedLocation(LineParams params);

    /** {@code javaasync/sourceLocation}: the line of the {@code .jasync} file for a line of its generated file; null if there is none. */
    @JsonRequest
    CompletableFuture<LineLocation> sourceLocation(LineParams params);

    /**
     * {@code javaasync/injectSmap}: writes the SMAP of every generated file into its compiled classes in the build
     * output, so that the debugger shows {@code .jasync} sources. Safe to repeat; the Java build (ECJ in jdt.ls) drops
     * the SMAP every time it recompiles a class, and the server also does this by itself every few seconds.
     */
    @JsonRequest
    CompletableFuture<InjectSmapResult> injectSmap();
}

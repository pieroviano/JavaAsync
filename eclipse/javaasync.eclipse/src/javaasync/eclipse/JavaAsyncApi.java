package javaasync.eclipse;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment;
import org.eclipse.lsp4j.services.LanguageServer;

/** The javaasync/* messages on top of the standard server interface, as in {@code javaasync.lsp.Protocol} of the server. */
@JsonSegment("javaasync")
public interface JavaAsyncApi extends LanguageServer {

    /** One project; every field but {@code root} is optional. Paths are file system paths or file: URIs. */
    class ProjectConfig {
        public String root;
        public List<String> classPath;
        public List<String> sourceRoots;
        public List<String> testSourceRoots;
        public String generatedRoot;
        public String testGeneratedRoot;
        public List<String> javaSourceRoots;
        public List<String> outputFolders;
        /** The Java release of the project (its compiler compliance); informational, the server does not use it yet. */
        public String release;

        public ProjectConfig() {
        }

        public ProjectConfig(String root) {
            this.root = root;
        }
    }

    class ConfigureParams {
        public List<ProjectConfig> projects;

        public ConfigureParams() {
        }

        public ConfigureParams(List<ProjectConfig> projects) {
            this.projects = projects;
        }
    }

    /** A 0-based line of a document. */
    class LineParams {
        public String uri;
        public int line;

        public LineParams() {
        }

        public LineParams(String uri, int line) {
            this.uri = uri;
            this.line = line;
        }
    }

    class LineLocation {
        public String uri;
        public int line;
        public List<Integer> lines;
    }

    class GenerateAllResult {
        public int generated;
        public int failed;
        public List<String> failedUris;
    }

    class InjectSmapResult {
        public int classes;
    }

    @JsonNotification
    void configure(ConfigureParams params);

    @JsonRequest
    CompletableFuture<GenerateAllResult> generateAll();

    @JsonRequest
    CompletableFuture<LineLocation> generatedLocation(LineParams params);

    @JsonRequest
    CompletableFuture<LineLocation> sourceLocation(LineParams params);

    @JsonRequest
    CompletableFuture<InjectSmapResult> injectSmap();
}

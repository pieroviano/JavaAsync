package javaasync.eclipse;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.lsp4e.LanguageServerWrapper;
import org.eclipse.lsp4e.LanguageServersRegistry;
import org.eclipse.lsp4e.LanguageServiceAccessor;

/** Generated Java files and the server's line mapping back to their {@code .jasync} source. */
public final class GeneratedSources {

    private GeneratedSources() {
    }

    /** True when the file is Java with the {@code @javaasync-generated} marker in its first lines. */
    public static boolean isGenerated(IFile file) {
        if (!"java".equals(file.getFileExtension()) || !file.isAccessible()) {
            return false;
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.getContents(true), file.getCharset()))) {
            String line;
            while (lines.size() < NavigationMapping.MARKER_LINES && (line = reader.readLine()) != null) {
                lines.add(line);
            }
        } catch (IOException | CoreException e) {
            return false;
        }
        return NavigationMapping.generatedSourceName(lines) != null;
    }

    /**
     * Where a 0-based line of a generated file comes from. The server answers; when it has no answer (it was just
     * started and has not been told about the project yet), the map files next to the generated file are read.
     * Starts the server when it is not running (a stack trace link can be the first thing the user does). Null when
     * there is no mapping. Blocks: do not call it on the UI thread.
     */
    public static JavaAsyncApi.LineLocation sourceLocation(IFile generated, int line) throws Exception {
        LanguageServerWrapper wrapper = wrapper(generated.getProject());
        String uri = generated.getLocationURI().toString();
        JavaAsyncApi.LineLocation answer = wrapper
                .execute(server -> ((JavaAsyncApi) server).sourceLocation(new JavaAsyncApi.LineParams(uri, line)))
                .get(30, TimeUnit.SECONDS);
        return answer != null ? answer : fromMapFiles(generated, line);
    }

    /**
     * The same answer from {@code X.java.jasyncmap} (source line of each generated line) and {@code X.java.smap}, whose
     * file section holds the project-relative path of the source.
     */
    public static JavaAsyncApi.LineLocation fromMapFiles(IFile generated, int line) {
        if (generated.getLocation() == null || generated.getProject().getLocation() == null) {
            return null;
        }
        Path java = generated.getLocation().toFile().toPath();
        try {
            JsonObject json = JsonParser.parseString(Files.readString(java.resolveSibling(java.getFileName() + ".jasyncmap"),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray lines = json.getAsJsonArray("lines");
            if (line < 0 || line >= lines.size()) {
                return null;
            }
            List<String> smap = Files.readAllLines(java.resolveSibling(java.getFileName() + ".smap"), StandardCharsets.UTF_8);
            int files = smap.indexOf("*F");
            if (files < 0 || files + 3 >= smap.size()) {
                return null;
            }
            Path source = generated.getProject().getLocation().toFile().toPath().resolve(smap.get(files + 2)).normalize();
            if (!Files.isRegularFile(source)) {
                return null;
            }
            JavaAsyncApi.LineLocation result = new JavaAsyncApi.LineLocation();
            result.uri = source.toUri().toString();
            result.line = lines.get(line).getAsInt() - 1;
            result.lines = List.of(result.line);
            return result;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static LanguageServerWrapper wrapper(IProject project) throws IOException {
        LanguageServerWrapper wrapper = LanguageServiceAccessor.getLSWrapper(project,
                LanguageServersRegistry.getInstance().getDefinition(ServerProvider.SERVER_ID));
        if (wrapper == null) {
            throw new IOException("The JavaAsync language server is not available.");
        }
        if (!wrapper.isActive()) {
            wrapper.start();
        }
        return wrapper;
    }
}

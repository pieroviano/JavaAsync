package javaasync.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GeneratedFilesTest {

    @TempDir
    Path dir;

    @Test
    void createsEachMissingFolderOnce() throws Exception {
        Path deep = dir.resolve("target/generated-sources/javaasync/demo");
        assertEquals(4, GeneratedFiles.createFolders(deep, 0));
        assertTrue(Files.isDirectory(deep));
        assertEquals(0, GeneratedFiles.createFolders(deep, 0));
        assertEquals(1, GeneratedFiles.createFolders(deep.resolve("inner"), 0));
    }

    @Test
    void pausesAfterEachNewFolder() throws Exception {
        long start = System.nanoTime();
        assertEquals(3, GeneratedFiles.createFolders(dir.resolve("a/b/c"), 40));
        assertTrue((System.nanoTime() - start) / 1_000_000 >= 3 * 40);
    }

    @Test
    void writesTheGeneratedFilesIntoNewFolders() throws Exception {
        Path java = dir.resolve("gen/demo/Greeter.java");
        GeneratedFiles.write(java, "// @javaasync-generated source=Greeter.jasync\nclass Greeter {}\n",
                javaasync.compiler.SourceMap.of("Greeter.jasync", "Greeter.java", new int[] {1, 1}), "src/main/jasync/demo/Greeter.jasync");
        assertTrue(Files.isRegularFile(java));
        assertTrue(Files.isRegularFile(GeneratedFiles.sibling(java, GeneratedFiles.MAP_SUFFIX)));
    }
}

package javaasync.lsp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javaasync.smap.SmapInjector;

/**
 * Keeps the SMAP in the compiled classes of the generated files. The Java build of the editor (ECJ in jdt.ls) writes
 * class files without it, and writes them again whenever it recompiles, so this runs repeatedly. A class file whose
 * modification time is the one this object left it with is not read again.
 */
final class SmapSync {

    /** Class files that are known to carry the right SMAP, with the modification time they have then. */
    private final Map<Path, Long> done = new HashMap<>();

    /** Injects into the classes of every generated file of the projects; returns the number of class files changed. */
    synchronized int injectAll(List<Project> projects) {
        int changed = 0;
        for (Project project : projects) {
            List<Path> generatedRoots = project.generatedRoots();
            for (Path generatedRoot : generatedRoots) {
                for (Path smapFile : smapFiles(generatedRoot)) {
                    changed += inject(project, generatedRoot, smapFile);
                }
            }
        }
        return changed;
    }

    private static List<Path> smapFiles(Path generatedRoot) {
        if (!Files.isDirectory(generatedRoot)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(generatedRoot)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(".java" + GeneratedFiles.SMAP_SUFFIX)).toList();
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    private int inject(Project project, Path generatedRoot, Path smapFile) {
        String smapName = smapFile.getFileName().toString();
        String javaName = smapName.substring(0, smapName.length() - GeneratedFiles.SMAP_SUFFIX.length());
        Path relative = generatedRoot.relativize(smapFile).getParent();
        String smap;
        try {
            smap = Files.readString(smapFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return 0;
        }
        int changed = 0;
        for (Path output : project.outputFolders()) {
            Path packageDir = relative == null ? output : output.resolve(relative);
            if (!Files.isDirectory(packageDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(packageDir)) {
                for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".class")).toList()) {
                    changed += injectClass(file, javaName, smap);
                }
            } catch (IOException | RuntimeException e) {
                // The folder is being rebuilt: the next round looks again.
            }
        }
        return changed;
    }

    private int injectClass(Path file, String javaName, String smap) {
        try {
            long modified = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            Long known = done.get(file);
            if (known != null && known == modified) {
                return 0;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (!javaName.equals(SmapInjector.sourceFile(bytes))) {
                return 0;
            }
            if (smap.equals(SmapInjector.read(bytes))) {
                done.put(file, modified);
                return 0;
            }
            Path temp = file.resolveSibling(file.getFileName() + ".jasync-tmp");
            try {
                Files.write(temp, SmapInjector.inject(bytes, smap));
                // The build rewrote the class meanwhile: keep its newer code, the next round injects again.
                if (Files.getLastModifiedTime(file).toMillis() != modified || Files.size(file) != size) {
                    return 0;
                }
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            done.put(file, Files.getLastModifiedTime(file).toMillis());
            return 1;
        } catch (IOException | RuntimeException e) {
            // Half-written by the build, or locked: not recorded, so the next round tries again.
            return 0;
        }
    }
}

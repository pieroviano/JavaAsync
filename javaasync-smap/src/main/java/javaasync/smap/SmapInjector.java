package javaasync.smap;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * Writes the JSR-45 {@code SourceDebugExtension} attribute (the SMAP) of a generated Java file into the class files
 * that were compiled from it, so that a debugger maps their lines to the {@code .jasync} source.
 *
 * <p>Only the attribute is added or replaced. The rest of the class file is copied by ASM without recomputing
 * frames or the maximum stack, so the code is unchanged.
 */
public final class SmapInjector {

    private SmapInjector() {
    }

    /** The class file with {@code smap} as its SourceDebugExtension, replacing the one it has. */
    public static byte[] inject(byte[] classFile, String smap) {
        Objects.requireNonNull(smap);
        ClassReader reader = new ClassReader(classFile);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitSource(String source, String debug) {
                super.visitSource(source, smap);
            }
        }, 0);
        return writer.toByteArray();
    }

    /** The SourceDebugExtension of the class file, or null if it has none. */
    public static String read(byte[] classFile) {
        String[] result = new String[1];
        new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitSource(String source, String debug) {
                result[0] = debug;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return result[0];
    }

    /** The {@code SourceFile} attribute of the class file, e.g. {@code Greeter.java}, or null. */
    public static String sourceFile(byte[] classFile) {
        String[] result = new String[1];
        new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitSource(String source, String debug) {
                result[0] = source;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return result[0];
    }

    /**
     * Injects the SMAP into every class file of a package directory that was compiled from the given Java file: those
     * whose {@code SourceFile} attribute is {@code sourceFileName} (the top-level and nested classes of the file).
     * Class files that already have exactly this SMAP are not rewritten.
     *
     * @param packageDir     the directory of the package in the class output, e.g. {@code target/classes/demo}
     * @param sourceFileName the name of the generated file, e.g. {@code Greeter.java}
     * @return the class files that were changed
     */
    public static List<Path> injectInto(Path packageDir, String sourceFileName, String smap) {
        List<Path> changed = new ArrayList<>();
        if (!Files.isDirectory(packageDir)) {
            return changed;
        }
        try (Stream<Path> files = Files.list(packageDir)) {
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".class")).sorted().toList()) {
                byte[] bytes = Files.readAllBytes(file);
                if (!sourceFileName.equals(sourceFile(bytes)) || smap.equals(read(bytes))) {
                    continue;
                }
                Files.write(file, inject(bytes, smap));
                changed.add(file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return changed;
    }
}

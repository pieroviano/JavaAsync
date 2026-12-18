package javaasync.smap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SmapInjectorTest {

    private static final String SMAP = "SMAP\nHello.java\nJavaAsync\n*S JavaAsync\n*F\n+ 1 Hello.jasync\n"
            + "src/main/jasync/demo/Hello.jasync\n*L\n1,3:1\n*E\n";

    @TempDir
    Path temp;

    private Path compile() throws IOException {
        Path source = temp.resolve("src/demo/Hello.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package demo;
                public class Hello {
                    public static String hi() { return new Hello().new Inner().text(); }
                    class Inner { String text() { return "hi"; } }
                }
                class Other { }
                """);
        Path classes = temp.resolve("classes");
        Files.createDirectories(classes);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "-d", classes.toString(), source.toString()));
        return classes;
    }

    @Test
    void injectsIntoEveryClassOfTheFileAndLeavesOthersAlone() throws IOException {
        Path classes = compile();
        Path other = classes.resolve("demo/Other.class");
        Files.writeString(temp.resolve("unrelated.txt"), "x");
        List<Path> changed = SmapInjector.injectInto(classes.resolve("demo"), "Hello.java", SMAP);

        assertEquals(3, changed.size(), "Hello, Hello$Inner and Other all come from Hello.java: " + changed);
        for (Path p : changed) {
            assertEquals(SMAP, SmapInjector.read(Files.readAllBytes(p)));
        }
        assertEquals(SMAP, SmapInjector.read(Files.readAllBytes(other)));

        List<Path> none = SmapInjector.injectInto(classes.resolve("demo"), "Elsewhere.java", SMAP);
        assertTrue(none.isEmpty());
    }

    @Test
    void injectedClassStillRuns() throws Exception {
        Path classes = compile();
        SmapInjector.injectInto(classes.resolve("demo"), "Hello.java", SMAP);
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertEquals("hi", loader.loadClass("demo.Hello").getMethod("hi").invoke(null));
        }
    }

    @Test
    void secondInjectionOfTheSameSmapChangesNothing() throws IOException {
        Path classes = compile();
        Path dir = classes.resolve("demo");
        SmapInjector.injectInto(dir, "Hello.java", SMAP);
        assertTrue(SmapInjector.injectInto(dir, "Hello.java", SMAP).isEmpty());
        // A different SMAP replaces the old one.
        String other = SMAP.replace("1,3:1", "1,3:5");
        assertEquals(3, SmapInjector.injectInto(dir, "Hello.java", other).size());
        assertEquals(other, SmapInjector.read(Files.readAllBytes(dir.resolve("Hello.class"))));
    }

    @Test
    void classWithoutSmapReadsNull() throws IOException {
        Path classes = compile();
        assertNull(SmapInjector.read(Files.readAllBytes(classes.resolve("demo/Hello.class"))));
        assertFalse(SmapInjector.injectInto(classes.resolve("missing"), "Hello.java", SMAP).iterator().hasNext());
    }
}

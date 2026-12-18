package javaasync.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;
import javaasync.smap.SmapInjector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InjectSmapMojoTest {

    @TempDir
    Path temp;

    @Test
    void writesTheSmapOfEachGeneratedFileIntoItsClasses() throws Exception {
        Path generated = temp.resolve("generated");
        Path java = generated.resolve("demo/Hello.java");
        Files.createDirectories(java.getParent());
        Files.writeString(java, "package demo;\npublic class Hello { class In { } }\n");
        String smap = "SMAP\nHello.java\nJavaAsync\n*S JavaAsync\n*F\n+ 1 Hello.jasync\nsrc/Hello.jasync\n*L\n1,2:1\n*E\n";
        Files.writeString(generated.resolve("demo/Hello.java.smap"), smap);
        Path classes = Files.createDirectories(temp.resolve("classes"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(),
                java.toString()));

        InjectSmapMojo mojo = new InjectSmapMojo();
        mojo.generatedDirectory = generated.toFile();
        mojo.classesDirectory = classes.toFile();
        mojo.execute();

        assertEquals(smap, SmapInjector.read(Files.readAllBytes(classes.resolve("demo/Hello.class"))));
        assertNotNull(SmapInjector.read(Files.readAllBytes(classes.resolve("demo/Hello$In.class"))));
    }
}

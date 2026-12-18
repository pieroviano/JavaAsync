package demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class AppTest {

    @Test
    void javaCallsAsyncMethod() throws Exception {
        assertEquals("Hello, World!", App.run("World"));
    }

    @Test
    void testsCanBeWrittenInJavaAsyncToo() throws Exception {
        assertEquals(5, new AsyncSum().sum(2, 3).get());
    }

    @Test
    void classesCarryTheSourceMapOfTheirJasyncFile() throws IOException {
        String main = sourceDebugExtension("demo/Greeter.class");
        assertTrue(main.startsWith("SMAP\nGreeter.java\nJavaAsync\n*S JavaAsync\n"), main);
        assertTrue(main.contains("\nsrc/main/jasync/demo/Greeter.jasync\n"), main);
        assertTrue(main.contains("*L\n"), main);

        String test = sourceDebugExtension("demo/AsyncSum.class");
        assertTrue(test.contains("\nsrc/test/jasync/demo/AsyncSum.jasync\n"), test);
    }

    @Test
    void javaClassesAreLeftAlone() throws IOException {
        assertEquals(null, sourceDebugExtension("demo/App.class"));
    }

    /** The SourceDebugExtension attribute of a class file on the class path, or null. */
    private static String sourceDebugExtension(String resource) throws IOException {
        try (InputStream in = AppTest.class.getClassLoader().getResourceAsStream(resource)) {
            DataInputStream data = new DataInputStream(in);
            data.readInt();
            data.readUnsignedShort();
            data.readUnsignedShort();
            int count = data.readUnsignedShort();
            String[] utf8 = new String[count];
            for (int i = 1; i < count; i++) {
                int tag = data.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = data.readUTF();
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> data.skipBytes(4);
                    case 5, 6 -> {
                        data.skipBytes(8);
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> data.skipBytes(2);
                    case 15 -> data.skipBytes(3);
                    default -> throw new IOException("constant pool tag " + tag);
                }
            }
            data.skipBytes(6);
            data.skipBytes(2 * data.readUnsignedShort());
            for (int member = 0; member < 2; member++) {
                int members = data.readUnsignedShort();
                for (int m = 0; m < members; m++) {
                    data.skipBytes(6);
                    skipAttributes(data);
                }
            }
            int attributes = data.readUnsignedShort();
            for (int a = 0; a < attributes; a++) {
                String name = utf8[data.readUnsignedShort()];
                byte[] body = new byte[data.readInt()];
                data.readFully(body);
                if ("SourceDebugExtension".equals(name)) {
                    return new String(body, StandardCharsets.UTF_8);
                }
            }
            return null;
        }
    }

    private static void skipAttributes(DataInputStream data) throws IOException {
        int attributes = data.readUnsignedShort();
        for (int a = 0; a < attributes; a++) {
            data.skipBytes(2);
            data.skipBytes(data.readInt());
        }
    }
}

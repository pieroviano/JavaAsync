package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javaasync.eclipse.JdkLocator;
import javaasync.eclipse.JdkLocator.Candidate;
import javaasync.eclipse.JdkLocator.Resolution;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class JdkLocatorTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** A fake runtime folder: bin/java, and a release file when {@code release} is not null. */
    private String runtime(String name, String release, boolean javac) throws IOException {
        Path home = temp.newFolder(name).toPath();
        Files.createDirectories(home.resolve("bin"));
        String exe = File.separatorChar == '\\' ? ".exe" : "";
        Files.writeString(home.resolve("bin/java" + exe), "");
        if (javac) {
            Files.writeString(home.resolve("bin/javac" + exe), "");
        }
        if (release != null) {
            Files.writeString(home.resolve("release"), release, StandardCharsets.UTF_8);
        }
        return home.toString();
    }

    private static String release(String version, String modules) {
        return "JAVA_VERSION=\"" + version + "\"\n" + (modules == null ? "" : "MODULES=\"" + modules + "\"\n");
    }

    @Test
    public void parsesMajorVersions() {
        assertEquals(25, JdkLocator.parseMajor("25.0.5"));
        assertEquals(25, JdkLocator.parseMajor("25"));
        assertEquals(8, JdkLocator.parseMajor("1.8.0_402"));
        assertEquals(-1, JdkLocator.parseMajor("abc"));
    }

    @Test
    public void acceptsAJdkWithTheCompilerModule() throws IOException {
        String home = runtime("ok", release("25.0.5", "java.base jdk.compiler"), false);
        Object result = JdkLocator.check(home, "test", 25);
        assertTrue(String.valueOf(result), result instanceof JdkLocator.Jdk);
        assertEquals(25, ((JdkLocator.Jdk) result).version());
    }

    @Test
    public void rejectsOldRuntimesRuntimesWithoutTheCompilerAndFoldersThatAreNotRuntimes() throws IOException {
        assertTrue(JdkLocator.check(runtime("old", release("21.0.1", "jdk.compiler"), false), "t", 25) instanceof String s
                && s.contains("too old"));
        assertTrue(JdkLocator.check(runtime("jre", release("25.0.5", "java.base"), true), "t", 25) instanceof String s
                && s.contains("jdk.compiler"));
        assertTrue(JdkLocator.check(runtime("norelease", null, true), "t", 25) instanceof String s
                && s.contains("release file"));
        assertTrue(JdkLocator.check(temp.newFolder("empty").getPath(), "t", 25) instanceof String s
                && s.contains("java"));
    }

    @Test
    public void withoutAModulesEntryTheRuntimeNeedsJavac() throws IOException {
        assertTrue(JdkLocator.check(runtime("nojavac", release("25.0.5", null), false), "t", 25) instanceof String);
        assertTrue(JdkLocator.check(runtime("javac", release("25.0.5", null), true), "t", 25) instanceof JdkLocator.Jdk);
    }

    @Test
    public void usesTheCandidatesInOrderAndSaysWhyTheOthersWereSkipped() throws IOException {
        String old = runtime("old", release("17.0.1", "jdk.compiler"), false);
        String first = runtime("first", release("25.0.5", "jdk.compiler"), false);
        String second = runtime("second", release("26", "jdk.compiler"), false);
        Resolution r = JdkLocator.resolve(List.of(new Candidate("preference", ""), new Candidate("installed", old),
                new Candidate("installed 2", first), new Candidate("JAVA_HOME", second)), 25);
        assertNotNull(r.jdk());
        assertEquals("installed 2", r.jdk().source());
        assertEquals(1, r.tried().size());
        assertEquals("installed", r.tried().get(0).source());
    }

    @Test
    public void aFailureNamesWhatWasTriedAndPointsToThePreferencePage() throws IOException {
        String old = runtime("old", release("17.0.1", "jdk.compiler"), false);
        Resolution r = JdkLocator.resolve(List.of(new Candidate("JAVA_HOME", old), new Candidate("none", null)), 25);
        assertNull(r.jdk());
        String message = JdkLocator.describeFailure(r.tried());
        assertTrue(message, message.contains("JAVA_HOME"));
        assertTrue(message, message.contains("too old"));
        assertTrue(message, message.contains("Preferences > JavaAsync"));
        assertTrue(JdkLocator.describeFailure(List.of()).contains("None was configured or found"));
    }

    @Test
    public void theEclipseLookupFindsARuntimeForTheServer() {
        Resolution r = JdkLocator.resolve();
        assertNotNull("this test runs on Java 25, which the lookup must find: " + r.tried(), r.jdk());
        assertTrue(r.jdk().version() >= 25);
    }
}

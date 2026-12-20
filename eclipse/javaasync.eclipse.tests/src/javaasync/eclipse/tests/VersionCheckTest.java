package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import javaasync.eclipse.VersionCheck;
import javaasync.eclipse.VersionCheck.BuildPluginVersion;
import org.junit.Test;

/** The cases of vscode/test/unit/versionCheck.test.ts: the same rules in Java. */
public class VersionCheckTest {

    private static String pom(String plugin, String properties) {
        return "<project>" + properties + "<build><plugins>" + plugin + "</plugins></build></project>";
    }

    @Test
    public void readsTheMavenPluginVersionAlsoFromAProperty() {
        assertEquals(new BuildPluginVersion("maven", "0.1.0"), VersionCheck.mavenPluginVersion(pom(
                "<plugin><groupId>javaasync</groupId><artifactId>javaasync-maven-plugin</artifactId><version>0.1.0</version></plugin>", "")));
        assertEquals("0.3.0", VersionCheck.mavenPluginVersion(pom(
                "<plugin><artifactId>javaasync-maven-plugin</artifactId><version>${javaasync.version}</version></plugin>",
                "<properties><javaasync.version>0.3.0</javaasync.version></properties>")).version());
    }

    @Test
    public void knowsWhenTheVersionIsNotStated() {
        assertNull(VersionCheck.mavenPluginVersion(pom("<plugin><artifactId>javaasync-maven-plugin</artifactId></plugin>", "")).version());
        assertNull(VersionCheck.mavenPluginVersion(pom(
                "<plugin><artifactId>javaasync-maven-plugin</artifactId><version>${missing}</version></plugin>", "")).version());
        assertNull(VersionCheck.mavenPluginVersion(pom("<plugin><artifactId>other</artifactId><version>1</version></plugin>", "")));
    }

    @Test
    public void ignoresVersionsOfDependenciesAndCommentsInsideThePlugin() {
        String text = pom("<plugin><artifactId>javaasync-maven-plugin</artifactId><dependencies><dependency><version>9.9</version>"
                + "</dependency></dependencies></plugin><!-- <plugin><artifactId>javaasync-maven-plugin</artifactId>"
                + "<version>8.8</version></plugin> -->", "");
        assertNull(VersionCheck.mavenPluginVersion(text).version());
    }

    @Test
    public void doesNotTakeTheVersionOfAnotherPluginAsTheOneOfOurs() {
        String text = pom("<plugin><artifactId>a</artifactId><version>1</version></plugin>"
                + "<plugin><artifactId>javaasync-maven-plugin</artifactId><version>0.2.0</version></plugin>", "");
        assertEquals("0.2.0", VersionCheck.mavenPluginVersion(text).version());
    }

    @Test
    public void readsTheGradlePluginVersionFromGroovyAndKotlinBuilds() {
        assertEquals("0.1.0", VersionCheck.gradlePluginVersion("plugins {\n  id 'java'\n  id 'dev.javaasync' version '0.1.0'\n}").version());
        assertEquals("0.4.0", VersionCheck.gradlePluginVersion("plugins {\n  id(\"dev.javaasync\") version \"0.4.0\"\n}").version());
        assertNull(VersionCheck.gradlePluginVersion("plugins { id 'dev.javaasync' }").version());
        assertNull(VersionCheck.gradlePluginVersion("// id 'dev.javaasync' version '1'\nplugins { id 'java' }"));
    }

    @Test
    public void reportsOnlyDifferingKnownVersions() {
        BuildPluginVersion maven = new BuildPluginVersion("maven", "0.1.0");
        VersionCheck.Mismatch mismatch = VersionCheck.compare("demo", maven, "0.2.0");
        assertEquals(new VersionCheck.Mismatch("maven", "demo", "0.1.0", "0.2.0"), mismatch);
        assertNotNull(mismatch);
        String text = VersionCheck.describe(mismatch);
        assertTrue(text, text.contains("0.1.0") && text.contains("0.2.0") && text.contains("javaasync-maven-plugin"));
        assertNull(VersionCheck.compare("demo", maven, "0.1.0"));
        assertNull(VersionCheck.compare("demo", new BuildPluginVersion("gradle", null), "0.2.0"));
        assertNull(VersionCheck.compare("demo", maven, null));
        assertNull(VersionCheck.compare("demo", maven, "dev"));
        assertNull(VersionCheck.compare("demo", null, "0.2.0"));
    }
}

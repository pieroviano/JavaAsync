package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.jar.JarFile;
import javaasync.eclipse.BundledServer;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.content.IContentType;
import org.junit.Test;
import org.osgi.framework.Bundle;

public class BundleTest {

    @Test
    public void bundleIsResolved() {
        Bundle bundle = Platform.getBundle(BundledServer.BUNDLE_ID);
        assertNotNull(bundle);
        assertTrue("state " + bundle.getState(), bundle.getState() >= Bundle.RESOLVED);
    }

    @Test
    public void bundleVersionFollowsTheProjectVersion() {
        Bundle bundle = Platform.getBundle(BundledServer.BUNDLE_ID);
        assertEquals(0, bundle.getVersion().getMajor());
        assertEquals(5, bundle.getVersion().getMinor());
    }

    @Test
    public void serverJarIsBundledAndRunnable() throws IOException {
        File jar = BundledServer.jar();
        assertTrue(jar.getPath(), jar.isFile());
        try (JarFile jarFile = new JarFile(jar)) {
            String mainClass = jarFile.getManifest().getMainAttributes().getValue("Main-Class");
            assertNotNull("Main-Class", mainClass);
            assertNotNull("shaded LSP4J", jarFile.getEntry("org/eclipse/lsp4j/services/LanguageServer.class"));
        }
    }

    @Test
    public void jasyncFilesHaveTheirOwnContentType() {
        IContentType type = Platform.getContentTypeManager().findContentTypeFor("Greeter.jasync");
        assertNotNull(type);
        assertEquals("javaasync.eclipse.jasync", type.getId());
        assertTrue(type.isKindOf(Platform.getContentTypeManager().getContentType("org.eclipse.core.runtime.text")));
    }

    @Test
    public void grammarAndLanguageConfigurationAreBundled() throws IOException {
        Bundle bundle = Platform.getBundle(BundledServer.BUNDLE_ID);
        for (String path : new String[] { "grammars/jasync.tmLanguage.json", "language-configuration.json" }) {
            assertNotNull(path, bundle.getEntry(path));
        }
        try (var in = bundle.getEntry("grammars/jasync.tmLanguage.json").openStream()) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(text.contains("storage.modifier.async.jasync"));
        }
    }
}

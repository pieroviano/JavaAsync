package javaasync.eclipse;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import org.eclipse.core.runtime.FileLocator;
import org.eclipse.core.runtime.Platform;
import org.osgi.framework.Bundle;

/** Locates the language server jar that the build copied into this bundle. */
public final class BundledServer {

    public static final String BUNDLE_ID = "javaasync.eclipse";
    public static final String JAR_PATH = "server/javaasync-language-server.jar";

    private BundledServer() {
    }

    /** The server jar as a file in the file system (unpacked from the bundle when it is not a directory). */
    public static File jar() throws IOException {
        Bundle bundle = Platform.getBundle(BUNDLE_ID);
        if (bundle == null) {
            throw new IOException("The bundle " + BUNDLE_ID + " is not installed");
        }
        URL entry = bundle.getEntry(JAR_PATH);
        if (entry == null) {
            throw new IOException("The language server jar " + JAR_PATH + " is missing from the bundle " + BUNDLE_ID);
        }
        try {
            return new File(FileLocator.toFileURL(entry).toURI()).getAbsoluteFile();
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }

    /** The version of the bundled compiler (Implementation-Version of the server jar), or "dev" if the jar does not say. */
    public static String version() {
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jar())) {
            java.util.jar.Manifest manifest = jar.getManifest();
            String version = manifest == null ? null : manifest.getMainAttributes().getValue("Implementation-Version");
            return version == null ? "dev" : version;
        } catch (IOException e) {
            return "dev";
        }
    }
}

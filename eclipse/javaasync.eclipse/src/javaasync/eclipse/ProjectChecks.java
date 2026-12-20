package javaasync.eclipse;

import java.util.List;
import java.util.Map;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.jdt.core.IJavaProject;

/**
 * Warnings about a project's setup, shown as markers on its build file (Problems view), not as dialogs: they stay until
 * the cause is gone, and are not shown twice.
 *
 * <ul>
 *   <li>A Maven project with {@code src/test/jasync}, whose {@code target/generated-test-sources/javaasync} is not a
 *       source folder: m2e does not add it without {@code build-helper:add-test-source}.</li>
 *   <li>A build that uses another JavaAsync version than the bundled compiler (the rules of {@code versionCheck.ts}).</li>
 * </ul>
 */
public final class ProjectChecks {

    public static final String MARKER = "javaasync.eclipse.projectProblem";
    private static final String KIND = "javaasync.kind";
    static final String KIND_TEST_FOLDER = "testFolder";
    static final String KIND_VERSION = "version";

    private ProjectChecks() {
    }

    public static String testFolderMessage() {
        return "JavaAsync: src/test/jasync exists, but target/generated-test-sources/javaasync is not a source folder of this project, "
                + "so the tests written in .jasync are not compiled. Add it with build-helper-maven-plugin (goal add-test-source) "
                + "and use Maven > Update Project. See docs/build-integration.md.";
    }

    /** Creates, keeps or removes the warnings of one project. */
    public static void update(IJavaProject java, String bundledVersion) throws CoreException {
        IProject project = java.getProject();
        IFile pom = project.getFile("pom.xml");
        boolean missing = pom.exists() && project.getFolder("src/test/jasync").exists()
                && !GeneratedFolders.hasGeneratedFolder(java, true);
        sync(pom, KIND_TEST_FOLDER, missing ? testFolderMessage() : null);

        Map<IFile, VersionCheck.Mismatch> mismatches = Preferences.getBoolean(Preferences.VERSION_CHECK)
                ? VersionCheck.check(List.of(project), bundledVersion) : Map.of();
        for (String name : new String[] { "pom.xml", "build.gradle", "build.gradle.kts" }) {
            IFile file = project.getFile(name);
            VersionCheck.Mismatch mismatch = mismatches.get(file);
            sync(file, KIND_VERSION, mismatch == null ? null : VersionCheck.describe(mismatch));
        }
    }

    /** Makes the markers of this kind on the file match the message: none for null. */
    private static void sync(IFile file, String kind, String message) throws CoreException {
        if (!file.exists()) {
            return;
        }
        boolean found = false;
        for (IMarker marker : file.findMarkers(MARKER, false, IResource.DEPTH_ZERO)) {
            if (kind.equals(marker.getAttribute(KIND)) && message != null && message.equals(marker.getAttribute(IMarker.MESSAGE))
                    && !found) {
                found = true;
            } else if (kind.equals(marker.getAttribute(KIND))) {
                marker.delete();
            }
        }
        if (message != null && !found) {
            IMarker marker = file.createMarker(MARKER);
            marker.setAttributes(new String[] { IMarker.MESSAGE, IMarker.SEVERITY, IMarker.LINE_NUMBER, KIND },
                    new Object[] { message, IMarker.SEVERITY_WARNING, 1, kind });
            JavaAsyncConsole.log(message);
        }
    }
}

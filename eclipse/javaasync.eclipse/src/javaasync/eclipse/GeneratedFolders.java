package javaasync.eclipse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.Path;
import org.eclipse.jdt.core.IClasspathAttribute;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;

/**
 * The generated source folders on a project's class path.
 *
 * <ul>
 *   <li>ECJ, which compiles the generated Java in Eclipse, warns about unused fields and lambda parameters of the
 *       generated state machines. The class path attribute {@code ignore_optional_problems} hides those warnings in
 *       the generated folders. m2e and Buildship rewrite the class path on Update Project and on synchronize, so
 *       {@link ProjectSync} calls {@link #ensure} on every class path change: the attribute is put back at once.</li>
 *   <li>A project without Maven or Gradle build file (a plain Eclipse project) gets the generated folders as source
 *       folders, if the preference {@code generatedFolder.addToSourcePaths} is on: the server writes the Java there,
 *       and Java files see the generated classes only if JDT compiles them.</li>
 * </ul>
 */
public final class GeneratedFolders {

    private GeneratedFolders() {
    }

    /** True if the entry is a generated JavaAsync folder (main or test). */
    public static boolean isGenerated(IClasspathEntry entry) {
        return entry.getEntryKind() == IClasspathEntry.CPE_SOURCE
                && (ProjectLayout.isMainGenerated(entry.getPath()) || ProjectLayout.isTestGenerated(entry.getPath()));
    }

    public static boolean hasIgnoreOptionalProblems(IClasspathEntry entry) {
        for (IClasspathAttribute attribute : entry.getExtraAttributes()) {
            if (IClasspathAttribute.IGNORE_OPTIONAL_PROBLEMS.equals(attribute.getName())
                    && "true".equals(attribute.getValue())) {
                return true;
            }
        }
        return false;
    }

    /** True if the project has a source folder for the generated main (or test) Java. */
    public static boolean hasGeneratedFolder(IJavaProject java, boolean test) throws CoreException {
        for (IClasspathEntry entry : java.getRawClasspath()) {
            if (entry.getEntryKind() == IClasspathEntry.CPE_SOURCE
                    && (test ? ProjectLayout.isTestGenerated(entry.getPath()) : ProjectLayout.isMainGenerated(entry.getPath()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Makes the class path right for the generated folders: the attribute on each, and, in a project without a build
     * file, the folders themselves. Changes the class path only when something is missing.
     *
     * @return true if the class path changed
     */
    public static boolean ensure(IJavaProject java) throws CoreException {
        IProject project = java.getProject();
        List<IClasspathEntry> entries = new ArrayList<>(Arrays.asList(java.getRawClasspath()));
        boolean changed = false;
        for (int i = 0; i < entries.size(); i++) {
            IClasspathEntry entry = entries.get(i);
            if (isGenerated(entry) && !hasIgnoreOptionalProblems(entry)) {
                entries.set(i, withIgnoreOptionalProblems(entry, false));
                changed = true;
            }
        }
        if (!ProjectLayout.isManaged(project) && Preferences.getBoolean(Preferences.ADD_TO_SOURCE_PATHS)) {
            changed |= addMissing(project, java, entries, false);
            if (project.getFolder("src/test/jasync").exists()) {
                changed |= addMissing(project, java, entries, true);
            }
        }
        if (changed) {
            JavaAsyncConsole.log("Setting the generated source folders of " + project.getName() + " on its class path.");
            java.setRawClasspath(entries.toArray(IClasspathEntry[]::new), null);
        }
        return changed;
    }

    private static boolean addMissing(IProject project, IJavaProject java, List<IClasspathEntry> entries, boolean test)
            throws CoreException {
        boolean present = entries.stream().anyMatch(e -> e.getEntryKind() == IClasspathEntry.CPE_SOURCE
                && (test ? ProjectLayout.isTestGenerated(e.getPath()) : ProjectLayout.isMainGenerated(e.getPath())));
        if (present) {
            return false;
        }
        IPath relative = new Path("target").append(test ? ProjectLayout.TEST_GENERATED : ProjectLayout.MAIN_GENERATED);
        IFolder folder = project.getFolder(relative);
        create(folder);
        IClasspathEntry entry = JavaCore.newSourceEntry(folder.getFullPath());
        entries.add(withIgnoreOptionalProblems(entry, test));
        return true;
    }

    private static void create(IFolder folder) throws CoreException {
        if (folder.exists()) {
            return;
        }
        if (folder.getParent() instanceof IFolder parent) {
            create(parent);
        }
        folder.create(IResource.FORCE | IResource.DERIVED, true, null);
    }

    /** The entry with the attribute added; the other attributes (m2e's, Buildship's) stay. */
    private static IClasspathEntry withIgnoreOptionalProblems(IClasspathEntry entry, boolean markTest) {
        List<IClasspathAttribute> attributes = new ArrayList<>();
        for (IClasspathAttribute attribute : entry.getExtraAttributes()) {
            if (!IClasspathAttribute.IGNORE_OPTIONAL_PROBLEMS.equals(attribute.getName())) {
                attributes.add(attribute);
            }
        }
        attributes.add(JavaCore.newClasspathAttribute(IClasspathAttribute.IGNORE_OPTIONAL_PROBLEMS, "true"));
        if (markTest && attributes.stream().noneMatch(a -> IClasspathAttribute.TEST.equals(a.getName()))) {
            attributes.add(JavaCore.newClasspathAttribute(IClasspathAttribute.TEST, "true"));
        }
        return JavaCore.newSourceEntry(entry.getPath(), entry.getInclusionPatterns(), entry.getExclusionPatterns(),
                entry.getOutputLocation(), attributes.toArray(IClasspathAttribute[]::new));
    }
}

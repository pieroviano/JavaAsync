package javaasync.eclipse.tests;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import javaasync.eclipse.GeneratedFolders;
import javaasync.eclipse.JavaAsyncApi;
import javaasync.eclipse.ProjectSync;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.JavaCore;

/** Helpers for the tests that import projects with m2e and Buildship. */
final class ImportSupport {

    private ImportSupport() {
    }

    static Path repo() {
        return Path.of(System.getProperty("javaasync.repo")).toAbsolutePath().normalize();
    }

    /** Waits until the workspace has no jobs for a moment; gives up after the time (a job that never ends is not our concern). */
    static void waitIdle(int seconds) throws InterruptedException {
        long end = System.currentTimeMillis() + seconds * 1000L;
        int quiet = 0;
        while (System.currentTimeMillis() < end && quiet < 6) {
            Thread.sleep(500);
            quiet = Job.getJobManager().isIdle() ? quiet + 1 : 0;
        }
        if (quiet < 6) {
            StringBuilder busy = new StringBuilder();
            for (Job job : Job.getJobManager().find(null)) {
                busy.append("\n  ").append(job.getName()).append(" (").append(job.getClass().getName()).append(", state ")
                        .append(job.getState()).append(')');
            }
            System.err.println("waitIdle: the workspace was not idle after " + seconds + " s. Jobs:" + busy);
        }
    }

    /** Copies a project folder without build output. */
    static void copy(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (name.equals("target") || name.equals("node_modules") || name.equals("build") || name.equals(".gradle")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** The source folders of the project on its class path, as "path (ignore_optional_problems)" for a message. */
    static List<String> sourceFolders(IProject project) {
        List<String> result = new ArrayList<>();
        try {
            for (IClasspathEntry entry : JavaCore.create(project).getRawClasspath()) {
                if (entry.getEntryKind() == IClasspathEntry.CPE_SOURCE) {
                    result.add(entry.getPath().removeFirstSegments(1) + (GeneratedFolders.hasIgnoreOptionalProblems(entry) ? " (ignore)" : ""));
                }
            }
        } catch (Exception e) {
            result.add(e.toString());
        }
        return result;
    }

    /** True if the generated folder ({@code main} or test) is a source folder of the project with the attribute. */
    static boolean generatedFolderIgnoresOptionalProblems(IProject project, boolean test) {
        try {
            boolean found = false;
            for (IClasspathEntry entry : JavaCore.create(project).getRawClasspath()) {
                if (GeneratedFolders.isGenerated(entry)
                        && (test ? entry.getPath().toString().contains("generated-test-sources")
                        : !entry.getPath().toString().contains("generated-test-sources"))) {
                    found = true;
                    if (!GeneratedFolders.hasIgnoreOptionalProblems(entry)) {
                        return false;
                    }
                }
            }
            return found;
        } catch (Exception e) {
            return false;
        }
    }

    /** What the last pass sent for the project, or null. */
    static JavaAsyncApi.ProjectConfig sent(IProject project) {
        for (JavaAsyncApi.ProjectConfig config : ProjectSync.lastSent()) {
            if (config.root.contains("/" + project.getName())) {
                return config;
            }
        }
        return null;
    }
}

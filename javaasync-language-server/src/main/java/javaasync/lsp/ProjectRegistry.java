package javaasync.lsp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The projects of the workspace. A document belongs to the project with the deepest root above it. */
final class ProjectRegistry implements AutoCloseable {

    private final Map<Path, Project> projects = new LinkedHashMap<>();

    /** Adds a project, or applies the configuration to the one with the same root. */
    synchronized Project add(ProjectConfig config) {
        Path root = Project.toPath(config.root()).toAbsolutePath().normalize();
        Project existing = projects.get(root);
        if (existing != null) {
            existing.update(config);
            return existing;
        }
        Project project = new Project(config);
        projects.put(root, project);
        return project;
    }

    synchronized List<Project> all() {
        return new ArrayList<>(projects.values());
    }

    /** The project of a {@code file:} document; a document outside every project gets one of its own: its directory. */
    synchronized Project forFile(String uri) {
        Path file = JavaAsyncServer.pathOf(uri);
        if (file == null) {
            throw new IllegalArgumentException("Not a file: URI: " + uri);
        }
        Project best = null;
        for (Project p : projects.values()) {
            if (file.startsWith(p.root()) && (best == null || p.root().getNameCount() > best.root().getNameCount())) {
                best = p;
            }
        }
        return best != null ? best : add(new ProjectConfig(file.getParent().toUri().toString()));
    }

    @Override
    public synchronized void close() {
        projects.values().forEach(Project::close);
        projects.clear();
    }
}

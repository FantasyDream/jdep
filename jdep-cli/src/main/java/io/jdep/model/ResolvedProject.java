package io.jdep.model;

import java.nio.file.Path;
import java.util.List;

public record ResolvedProject(Path root, List<ResolvedModule> modules) {
    public ResolvedProject {
        modules = List.copyOf(modules);
    }
}

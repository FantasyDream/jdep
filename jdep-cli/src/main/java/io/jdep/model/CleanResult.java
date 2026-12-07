package io.jdep.model;

import java.nio.file.Path;
import java.util.List;

public record CleanResult(
        List<ModuleClean> modules,
        GcStats gc,
        boolean cacheCleared
) {
    public CleanResult {
        modules = List.copyOf(modules);
    }

    public record ModuleClean(String module, Path link, boolean removed) {
    }

    public record GcStats(
            int removedViews,
            int removedRepoEntries,
            int removedProjects,
            int removedLogs,
            int removedTmp,
            int removedLocks
    ) {
    }
}

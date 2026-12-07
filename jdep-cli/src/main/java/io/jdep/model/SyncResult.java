package io.jdep.model;

import io.jdep.linker.IgnoreChecker;

import java.util.List;

public record SyncResult(List<ModuleSyncResult> modules, double elapsedSeconds, IgnoreChecker.IgnoreStatus ignoreStatus) {
    public SyncResult {
        modules = List.copyOf(modules);
    }

    public boolean partial() {
        return modules.stream().anyMatch(ModuleSyncResult::partial);
    }
}

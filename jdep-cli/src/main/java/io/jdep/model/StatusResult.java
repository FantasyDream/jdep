package io.jdep.model;

import io.jdep.linker.IgnoreChecker;
import io.jdep.linker.ProjectLinker;

import java.nio.file.Path;
import java.util.List;

public record StatusResult(
        String buildSystem,
        List<ModuleStatus> modules,
        IgnoreChecker.IgnoreStatus ignoreStatus
) {
    public StatusResult {
        modules = List.copyOf(modules);
    }

    public boolean healthy() {
        for (ModuleStatus module : modules) {
            if (!module.linkState().healthy()) {
                return false;
            }
            if (module.manifest() != null && "PARTIAL".equals(module.manifest().status())) {
                return false;
            }
        }
        return true;
    }

    public record ModuleStatus(
            String module,
            Path moduleDir,
            ProjectLinker.LinkState linkState,
            ViewManifest manifest,
            int original,
            int decompiled,
            int mixed,
            int unavailable,
            int reactor,
            String syncState,
            String lastTrigger,
            String lastError
    ) {
        public ModuleStatus(
                String module,
                Path moduleDir,
                ProjectLinker.LinkState linkState,
                ViewManifest manifest,
                int original,
                int decompiled,
                int mixed,
                int unavailable,
                int reactor
        ) {
            this(module, moduleDir, linkState, manifest, original, decompiled, mixed, unavailable, reactor, null, null, null);
        }
    }
}

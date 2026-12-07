package io.jdep.model;

import java.nio.file.Path;
import java.util.List;

public record ModuleSyncResult(
        String module,
        Path moduleDir,
        Path link,
        ClasspathView view,
        int original,
        int decompiled,
        int mixed,
        int unavailable,
        int reactor,
        List<String> failures
) {
    public ModuleSyncResult {
        failures = List.copyOf(failures);
    }

    public boolean partial() {
        return unavailable > 0 || "PARTIAL".equals(view.manifest().status());
    }
}

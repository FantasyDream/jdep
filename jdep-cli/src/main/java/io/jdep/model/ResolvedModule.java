package io.jdep.model;

import java.nio.file.Path;
import java.util.List;

public record ResolvedModule(
        String groupId,
        String artifactId,
        Path baseDir,
        int javaVersion,
        List<ResolvedArtifact> artifacts
) {
    public ResolvedModule {
        artifacts = List.copyOf(artifacts);
    }
}

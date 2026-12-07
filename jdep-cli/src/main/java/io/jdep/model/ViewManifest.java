package io.jdep.model;

import java.util.List;

public record ViewManifest(
        int schemaVersion,
        String classpathHash,
        String classpathType,
        int javaVersion,
        String status,
        List<ViewArtifact> artifacts
) {
    public ViewManifest {
        artifacts = List.copyOf(artifacts);
    }
}

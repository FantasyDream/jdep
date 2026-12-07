package io.jdep.model;

import java.nio.file.Path;

public record ResolvedArtifact(
        String groupId,
        String artifactId,
        String version,
        String classifier,
        String type,
        String scope,
        Path jar,
        boolean reactor
) {
    public String coordinate() {
        if (classifier == null || classifier.isBlank()) {
            return groupId + ":" + artifactId + ":" + version;
        }
        return groupId + ":" + artifactId + ":" + classifier + ":" + version;
    }

    public String identity() {
        return groupId + ":" + artifactId;
    }
}

package io.jdep.model;

import java.util.List;

public record ResolvedSnapshot(
        int schemaVersion,
        String generatedAt,
        String trigger,
        String projectRoot,
        boolean offline,
        String javaHome,
        String mavenExecutable,
        String localRepository,
        String userSettingsFile,
        String globalSettingsFile,
        List<String> activeProfiles,
        List<SnapshotModule> modules
) {
    public record SnapshotModule(
            String groupId,
            String artifactId,
            String baseDir,
            int javaVersion,
            String scope,
            String fastFingerprint,
            String pomFingerprint,
            List<SnapshotArtifact> artifacts
    ) {
    }

    public record SnapshotArtifact(
            String groupId,
            String artifactId,
            String version,
            String classifier,
            String type,
            String scope,
            String jar,
            boolean reactor
    ) {
    }
}

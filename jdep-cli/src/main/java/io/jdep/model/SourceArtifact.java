package io.jdep.model;

import java.nio.file.Path;

public record SourceArtifact(ResolvedArtifact artifact, SourceMetadata metadata, Path sourceRoot) {
    public static SourceArtifact reactor(ResolvedArtifact artifact) {
        return new SourceArtifact(artifact, new SourceMetadata(
                artifact.coordinate(),
                SourceType.REACTOR,
                "",
                "",
                null,
                null,
                SourceStatus.SKIPPED,
                "reactor 模块，使用项目源码",
                null
        ), null);
    }

    public static SourceArtifact unavailable(ResolvedArtifact artifact, String binaryHash, String reason) {
        return new SourceArtifact(artifact, new SourceMetadata(
                artifact.coordinate(),
                SourceType.UNAVAILABLE,
                binaryHash == null ? "" : binaryHash,
                "",
                null,
                null,
                SourceStatus.FAILED,
                reason,
                null
        ), null);
    }
}

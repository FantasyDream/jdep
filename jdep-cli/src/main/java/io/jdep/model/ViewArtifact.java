package io.jdep.model;

public record ViewArtifact(
        String coordinate,
        String sourceType,
        String contentHash,
        String status,
        String cacheKey,
        String reason
) {
}

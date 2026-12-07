package io.jdep.model;

public record SourceMetadata(
        String coordinate,
        SourceType sourceType,
        String binaryHash,
        String sourceHash,
        String decompiler,
        String decompilerVersion,
        SourceStatus status,
        String reason,
        String cacheKey,
        String lastUsedAt
) {
    public SourceMetadata(
            String coordinate,
            SourceType sourceType,
            String binaryHash,
            String sourceHash,
            String decompiler,
            String decompilerVersion,
            SourceStatus status,
            String reason,
            String cacheKey
    ) {
        this(coordinate, sourceType, binaryHash, sourceHash, decompiler, decompilerVersion, status, reason, cacheKey, null);
    }

    public SourceMetadata withLastUsedAt(String timestamp) {
        return new SourceMetadata(
                coordinate, sourceType, binaryHash, sourceHash, decompiler, decompilerVersion, status, reason, cacheKey, timestamp
        );
    }
}

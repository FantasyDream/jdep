package io.jdep.store;

import io.jdep.config.JdepPaths;
import io.jdep.model.ResolvedArtifact;
import io.jdep.model.SourceArtifact;
import io.jdep.model.SourceMetadata;
import io.jdep.model.SourceStatus;
import io.jdep.model.SourceType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

public final class SourceStore {
    private static final Duration TOUCH_INTERVAL = Duration.ofHours(1);

    private final JdepPaths paths;

    public SourceStore(JdepPaths paths) {
        this.paths = paths;
    }

    public Optional<SourceArtifact> find(ResolvedArtifact artifact, String binaryHash) {
        Path base = artifactDir(artifact);
        if (!Files.isDirectory(base)) {
            return Optional.empty();
        }
        try (Stream<Path> children = Files.list(base)) {
            Optional<SourceArtifact> hit = children
                    .filter(Files::isDirectory)
                    .map(dir -> readIfMatch(dir, artifact, binaryHash))
                    .flatMap(Optional::stream)
                    .min(Comparator
                            .comparingInt((SourceArtifact item) -> item.metadata().status() == SourceStatus.COMPLETE ? 0 : 1)
                            .thenComparingInt(item -> rank(item.metadata().sourceType())));
            hit.ifPresent(found -> touchUsed(found.sourceRoot().getParent(), found.metadata()));
            return hit;
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public SourceArtifact publish(ResolvedArtifact artifact, SourceMetadata metadata, Path ownedSources) {
        String cacheKey = metadata.cacheKey();
        Path target = artifactDir(artifact).resolve(cacheKey);
        Path lock = paths.locks().resolve(cacheKey + ".lock");
        return Fs.withLock(lock, () -> {
            if (Files.isRegularFile(target.resolve("metadata.json"))) {
                Fs.deleteRecursive(ownedSources);
                SourceArtifact loaded = load(target, artifact);
                touchUsed(target, loaded.metadata());
                return loaded;
            }
            Path staging = paths.tmp().resolve("publish-" + cacheKey + "-" + UUID.randomUUID());
            Files.createDirectories(staging);
            Path stagedSources = staging.resolve("sources");
            Files.move(ownedSources, stagedSources);
            Fs.setReadOnly(stagedSources);
            SourceMetadata stamped = metadata.lastUsedAt() == null
                    ? metadata.withLastUsedAt(Instant.now().toString())
                    : metadata;
            MetadataFiles.writeMetadata(staging.resolve("metadata.json"), stamped);
            Files.createDirectories(target.getParent());
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.FileAlreadyExistsException ex) {
                Fs.deleteRecursive(staging);
            }
            return load(target, artifact);
        });
    }

    public Path artifactDir(ResolvedArtifact artifact) {
        String version = artifact.version() == null || artifact.version().isBlank() ? "unknown" : artifact.version();
        return paths.repository()
                .resolve(artifact.groupId().replace('.', '/'))
                .resolve(safe(artifact.artifactId()))
                .resolve(safe(version));
    }

    public static String cacheKey(String binaryHash, String strategy) {
        return HashUtils.sha256(binaryHash + "\n" + strategy).substring(0, 32);
    }

    private Optional<SourceArtifact> readIfMatch(Path dir, ResolvedArtifact artifact, String binaryHash) {
        Path metadataFile = dir.resolve("metadata.json");
        if (!Files.isRegularFile(metadataFile)) {
            return Optional.empty();
        }
        try {
            SourceMetadata metadata = MetadataFiles.readMetadata(metadataFile);
            if (!binaryHash.equals(metadata.binaryHash())) {
                return Optional.empty();
            }
            if (metadata.status() == SourceStatus.FAILED) {
                return Optional.empty();
            }
            if (!Files.isDirectory(dir.resolve("sources"))) {
                return Optional.empty();
            }
            return Optional.of(new SourceArtifact(artifact, metadata, dir.resolve("sources")));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static void touchUsed(Path entryDir, SourceMetadata metadata) {
        if (entryDir == null || metadata == null) {
            return;
        }
        Instant now = Instant.now();
        if (metadata.lastUsedAt() != null) {
            try {
                if (Duration.between(Instant.parse(metadata.lastUsedAt()), now).compareTo(TOUCH_INTERVAL) < 0) {
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        Path file = entryDir.resolve("metadata.json");
        try {
            if (!Files.isWritable(file)) {
                file.toFile().setWritable(true, false);
            }
            MetadataFiles.writeMetadata(file, metadata.withLastUsedAt(now.toString()));
        } catch (RuntimeException ignored) {
        }
    }

    private SourceArtifact load(Path dir, ResolvedArtifact artifact) {
        SourceMetadata metadata = MetadataFiles.readMetadata(dir.resolve("metadata.json"));
        return new SourceArtifact(artifact, metadata, dir.resolve("sources"));
    }

    private static int rank(SourceType type) {
        return switch (type) {
            case ORIGINAL -> 0;
            case MIXED -> 1;
            case DECOMPILED -> 2;
            default -> 9;
        };
    }

    public static String safe(String value) {
        return value.replaceAll("[^A-Za-z0-9._+-]", "_");
    }
}

package io.jdep.source;

import io.jdep.model.ResolvedArtifact;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class SourceJarLocator {
    private SourceJarLocator() {
    }

    public static Path locate(ResolvedArtifact artifact) {
        if (artifact.jar() == null || artifact.jar().getParent() == null) {
            return null;
        }
        Path dir = artifact.jar().getParent();
        List<Path> candidates = new ArrayList<>();
        candidates.add(dir.resolve(artifact.artifactId() + "-" + artifact.version() + "-sources.jar"));
        if (artifact.classifier() != null && !artifact.classifier().isBlank()) {
            candidates.add(dir.resolve(artifact.artifactId() + "-" + artifact.version() + "-" + artifact.classifier() + "-sources.jar"));
        }
        String filename = artifact.jar().getFileName().toString();
        if (filename.endsWith(".jar")) {
            candidates.add(dir.resolve(filename.substring(0, filename.length() - 4) + "-sources.jar"));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate) && Files.isRegularFile(artifact.jar()) && !candidate.equals(artifact.jar())) {
                return candidate;
            }
        }
        return null;
    }
}

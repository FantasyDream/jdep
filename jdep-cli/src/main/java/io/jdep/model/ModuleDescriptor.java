package io.jdep.model;

import java.nio.file.Path;

public record ModuleDescriptor(
        String groupId,
        String artifactId,
        String packaging,
        Path baseDir,
        int javaVersion,
        boolean javaVersionExplicit
) {
    public String identity() {
        return groupId + ":" + artifactId;
    }
}

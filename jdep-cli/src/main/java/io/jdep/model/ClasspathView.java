package io.jdep.model;

import java.nio.file.Path;

public record ClasspathView(String classpathHash, Path path, ViewManifest manifest) {
}

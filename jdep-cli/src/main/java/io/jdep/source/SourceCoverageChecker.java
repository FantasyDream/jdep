package io.jdep.source;

import io.jdep.JdepException;
import io.jdep.config.JdepConfig;
import io.jdep.view.ClassFileInspector;
import io.jdep.view.ClassFileInspector.ClassEntry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SourceCoverageChecker {
    private final ClassFileInspector inspector;

    public SourceCoverageChecker(ClassFileInspector inspector) {
        this.inspector = inspector;
    }

    public record Coverage(int topLevelClasses, int matched) {
        public double ratio() {
            if (topLevelClasses == 0) {
                return matched > 0 ? 1.0 : 0.0;
            }
            return (double) matched / topLevelClasses;
        }
    }

    public Coverage check(Path binaryJar, Path sourceRoot, int javaVersion) {
        try {
            int topLevel = 0;
            int matched = 0;
            for (ClassEntry entry : inspector.inspect(binaryJar, javaVersion)) {
                if (entry.inner() || entry.moduleInfo() || entry.packageInfo()) {
                    continue;
                }
                topLevel++;
                if (Files.isRegularFile(sourceRoot.resolve(entry.sourceRelativePath()))) {
                    matched++;
                }
            }
            if (topLevel == 0 && hasJava(sourceRoot)) {
                return new Coverage(0, 1);
            }
            return new Coverage(topLevel, matched);
        } catch (IOException ex) {
            throw new JdepException("检查源码覆盖失败: " + binaryJar, ex);
        }
    }

    private static boolean hasJava(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (var walk = Files.walk(root)) {
            return walk.anyMatch(path -> path.toString().endsWith(".java"));
        }
    }
}

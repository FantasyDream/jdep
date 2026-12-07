package io.jdep.source.decompiler;

import io.jdep.JdepException;
import io.jdep.Log;
import org.jetbrains.java.decompiler.main.Fernflower;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.Manifest;

public final class VineflowerDecompiler {
    public void decompile(Path jar, Path output) {
        try {
            Files.createDirectories(output);
        } catch (IOException ex) {
            throw new JdepException("创建反编译目录失败: " + output, ex);
        }
        Map<String, Object> options = new HashMap<>(IFernflowerPreferences.DEFAULTS);
        options.put(IFernflowerPreferences.BANNER,
                "// Decompiled by JDep with Vineflower " + DecompilerInfo.VERSION + ". Not original source.\n");
        options.put(IFernflowerPreferences.THREADS, "1");
        options.put(IFernflowerPreferences.INCLUDE_JAVA_RUNTIME, "0");
        options.put(IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "1");
        options.put(IFernflowerPreferences.IGNORE_INVALID_BYTECODE, "1");
        options.put(IFernflowerPreferences.BYTECODE_SOURCE_MAPPING, "0");
        options.put(IFernflowerPreferences.LOG_LEVEL, "WARN");
        QuietLogger logger = new QuietLogger();
        logger.setSeverity(Log.verbose ? IFernflowerLogger.Severity.WARN : IFernflowerLogger.Severity.ERROR);
        try {
            Fernflower fernflower = new Fernflower(new DirectorySaver(output), options, logger);
            fernflower.addSource(jar.toFile());
            fernflower.decompileContext();
        } catch (RuntimeException ex) {
            throw new JdepException("反编译失败: " + jar.getFileName() + " (" + ex.getMessage() + ")", ex);
        }
    }

    private static final class DirectorySaver implements IResultSaver {
        private final Path root;

        private DirectorySaver(Path root) {
            this.root = root.toAbsolutePath().normalize();
        }

        @Override
        public void saveFolder(String path) {
            try {
                Files.createDirectories(resolve(path, null));
            } catch (IOException ex) {
                throw new JdepException("创建反编译目录失败", ex);
            }
        }

        @Override
        public void copyFile(String source, String path, String entryName) {
        }

        @Override
        public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
            write(path, entryName == null || entryName.isBlank() ? qualifiedName + ".java" : entryName, content);
        }

        @Override
        public void createArchive(String path, String archiveName, Manifest manifest) {
        }

        @Override
        public void saveDirEntry(String path, String archiveName, String entryName) {
        }

        @Override
        public void copyEntry(String source, String path, String archiveName, String entry) {
        }

        @Override
        public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
            write(path, entryName, content);
        }

        @Override
        public void closeArchive(String path, String archiveName) {
        }

        private void write(String path, String entryName, String content) {
            if (content == null || entryName == null || entryName.isBlank()) {
                return;
            }
            try {
                Path target = resolve(path, entryName);
                Files.createDirectories(target.getParent());
                Files.writeString(target, normalizeBanner(content), StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new JdepException("写入反编译源码失败: " + entryName, ex);
            }
        }

        private static String normalizeBanner(String content) {
            String banner = "// Decompiled by JDep with Vineflower " + DecompilerInfo.VERSION + ". Not original source.";
            if (content.startsWith(banner) && !content.startsWith(banner + "\n")) {
                return banner + "\n" + content.substring(banner.length());
            }
            return content;
        }

        private Path resolve(String path, String entryName) {
            Path base = root;
            if (path != null && !path.isBlank()) {
                Path candidate = Path.of(path);
                base = candidate.isAbsolute() ? candidate.normalize() : root.resolve(candidate).normalize();
                if (!base.startsWith(root)) {
                    base = root;
                }
            }
            if (entryName == null) {
                return base;
            }
            Path target = base.resolve(entryName).normalize();
            if (!target.startsWith(root)) {
                throw new JdepException("反编译输出路径越界: " + entryName);
            }
            return target;
        }
    }

    private static final class QuietLogger extends IFernflowerLogger {
        @Override
        public void writeMessage(String message, Severity severity) {
            if (severity == Severity.ERROR) {
                Log.warn(message);
            } else {
                Log.debug(message);
            }
        }

        @Override
        public void writeMessage(String message, Severity severity, Throwable throwable) {
            if (severity == Severity.ERROR || severity == Severity.WARN) {
                Log.warn(message + (throwable.getMessage() == null ? "" : ": " + throwable.getMessage()));
            }
        }
    }
}

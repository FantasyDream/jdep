package io.jdep.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jdep.Log;
import io.jdep.model.ClasspathType;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public final class JdepConfig {
    public record CacheConfig(int repoUnusedTtlDays, int logRetentionDays) {
    }

    public record AutoSyncConfig(boolean enabled, ClasspathType defaultScope, boolean notifyStderr, List<String> excludePaths) {
        public AutoSyncConfig {
            excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
        }
    }

    private final int parallelism;
    private final long maxZipBytes;
    private final long maxEntryBytes;
    private final int maxZipEntries;
    private final CacheConfig cache;
    private final AutoSyncConfig autoSync;

    public JdepConfig(int parallelism, long maxZipBytes, long maxEntryBytes, int maxZipEntries) {
        this(parallelism, maxZipBytes, maxEntryBytes, maxZipEntries,
                new CacheConfig(30, 7),
                new AutoSyncConfig(true, ClasspathType.COMPILE, true, List.of()));
    }

    public JdepConfig(int parallelism, long maxZipBytes, long maxEntryBytes, int maxZipEntries,
                      CacheConfig cache, AutoSyncConfig autoSync) {
        this.parallelism = parallelism;
        this.maxZipBytes = maxZipBytes;
        this.maxEntryBytes = maxEntryBytes;
        this.maxZipEntries = maxZipEntries;
        this.cache = cache;
        this.autoSync = autoSync;
    }

    public static JdepConfig load(JdepPaths paths) {
        int processors = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        int parallelism = Math.min(4, Math.max(2, processors));
        long maxZip = 512L * 1024 * 1024;
        long maxEntry = 64L * 1024 * 1024;
        int maxEntries = 200_000;
        int repoUnusedTtlDays = 30;
        int logRetentionDays = 7;
        boolean autoEnabled = true;
        ClasspathType defaultScope = ClasspathType.COMPILE;
        boolean notifyStderr = true;
        List<String> excludePaths = List.of();
        if (!Files.isRegularFile(paths.configFile())) {
            return new JdepConfig(parallelism, maxZip, maxEntry, maxEntries,
                    new CacheConfig(repoUnusedTtlDays, logRetentionDays),
                    new AutoSyncConfig(autoEnabled, defaultScope, notifyStderr, excludePaths));
        }
        try {
            JsonNode node = new ObjectMapper().readTree(paths.configFile().toFile());
            if (node.has("parallelism")) {
                parallelism = Math.max(1, node.get("parallelism").asInt(parallelism));
            }
            if (node.has("maxZipBytes")) {
                maxZip = node.get("maxZipBytes").asLong(maxZip);
            }
            if (node.has("maxEntryBytes")) {
                maxEntry = node.get("maxEntryBytes").asLong(maxEntry);
            }
            if (node.has("maxZipEntries")) {
                maxEntries = node.get("maxZipEntries").asInt(maxEntries);
            }
            JsonNode cacheNode = node.path("cache");
            if (cacheNode.isObject()) {
                repoUnusedTtlDays = Math.max(1, cacheNode.path("repoUnusedTtlDays").asInt(repoUnusedTtlDays));
                logRetentionDays = Math.max(1, cacheNode.path("logRetentionDays").asInt(logRetentionDays));
            }
            JsonNode autoNode = node.path("autoSync");
            if (autoNode.isObject()) {
                autoEnabled = autoNode.path("enabled").asBoolean(autoEnabled);
                if (autoNode.has("defaultScope") && autoNode.get("defaultScope").isTextual()) {
                    defaultScope = ClasspathType.parse(autoNode.get("defaultScope").asText());
                }
                notifyStderr = autoNode.path("notifyStderr").asBoolean(notifyStderr);
                if (autoNode.has("excludePaths") && autoNode.get("excludePaths").isArray()) {
                    List<String> list = new ArrayList<>();
                    for (JsonNode item : autoNode.get("excludePaths")) {
                        if (item.isTextual() && !item.asText().isBlank()) {
                            list.add(item.asText().trim());
                        }
                    }
                    excludePaths = list;
                }
            }
        } catch (IOException | RuntimeException ex) {
            Log.warn("忽略无法读取的配置 " + paths.configFile() + ": " + ex.getMessage());
        }
        return new JdepConfig(parallelism, maxZip, maxEntry, maxEntries,
                new CacheConfig(repoUnusedTtlDays, logRetentionDays),
                new AutoSyncConfig(autoEnabled, defaultScope, notifyStderr, excludePaths));
    }

    public int parallelism() {
        return parallelism;
    }

    public long maxZipBytes() {
        return maxZipBytes;
    }

    public long maxEntryBytes() {
        return maxEntryBytes;
    }

    public int maxZipEntries() {
        return maxZipEntries;
    }

    public CacheConfig cache() {
        return cache;
    }

    public AutoSyncConfig autoSync() {
        return autoSync;
    }
}

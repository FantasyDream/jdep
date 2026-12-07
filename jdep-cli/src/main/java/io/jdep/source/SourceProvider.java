package io.jdep.source;

import io.jdep.JdepException;
import io.jdep.Log;
import io.jdep.config.JdepConfig;
import io.jdep.config.JdepPaths;
import io.jdep.model.FetchOutcome;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedArtifact;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ResolvedProject;
import io.jdep.model.SourceArtifact;
import io.jdep.model.SourceMetadata;
import io.jdep.model.SourceStatus;
import io.jdep.model.SourceType;
import io.jdep.resolver.BuildSystem;
import io.jdep.source.decompiler.DecompilerInfo;
import io.jdep.source.decompiler.VineflowerDecompiler;
import io.jdep.store.Fs;
import io.jdep.store.HashUtils;
import io.jdep.store.SourceStore;
import io.jdep.view.ClassFileInspector;
import io.jdep.view.ClassFileInspector.ClassEntry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class SourceProvider {
    private final JdepPaths paths;
    private final JdepConfig config;
    private final SourceStore store;
    private final ZipExtractor extractor;
    private final SourceCoverageChecker coverageChecker;
    private final VineflowerDecompiler decompiler;
    private final ClassFileInspector inspector;

    public SourceProvider(JdepPaths paths, JdepConfig config, SourceStore store,
                          ZipExtractor extractor, SourceCoverageChecker coverageChecker,
                          VineflowerDecompiler decompiler, ClassFileInspector inspector) {
        this.paths = paths;
        this.config = config;
        this.store = store;
        this.extractor = extractor;
        this.coverageChecker = coverageChecker;
        this.decompiler = decompiler;
        this.inspector = inspector;
    }

    public Session newSession() {
        return new Session();
    }

    public final class Session {
        private final Map<Path, String> binaryHashes = new ConcurrentHashMap<>();
        private final Map<Path, Boolean> hasClassesCache = new ConcurrentHashMap<>();
        private final Map<String, SourceArtifact> preparedCache = new ConcurrentHashMap<>();

        public FetchOutcome prefetch(BuildSystem buildSystem, ResolvedProject project, ProjectContext context) {
            if (context.offline()) {
                return FetchOutcome.skipped();
            }
            boolean remote = project.modules().stream()
                    .flatMap(module -> module.artifacts().stream())
                    .anyMatch(this::needsRemote);
            if (!remote) {
                return FetchOutcome.skipped();
            }
            return buildSystem.fetchSources(project, context);
        }

        public List<SourceArtifact> prepare(ResolvedModule module, FetchOutcome fetch) {
            ExecutorService pool = Executors.newFixedThreadPool(config.parallelism());
            try {
                List<Future<SourceArtifact>> futures = new ArrayList<>();
                for (ResolvedArtifact artifact : module.artifacts()) {
                    futures.add(pool.submit(() -> prepareCached(artifact, module.javaVersion(), fetch)));
                }
                List<SourceArtifact> prepared = new ArrayList<>();
                for (Future<SourceArtifact> future : futures) {
                    prepared.add(future.get());
                }
                return prepared;
            } catch (Exception ex) {
                throw new JdepException("准备依赖源码失败: " + ex.getMessage(), ex);
            } finally {
                pool.shutdownNow();
            }
        }

        private boolean needsRemote(ResolvedArtifact artifact) {
            if (artifact.reactor() || artifact.jar() == null || !Files.isRegularFile(artifact.jar())) {
                return false;
            }
            if (!hasClasses(artifact.jar())) {
                return false;
            }
            String binaryHash = binaryHash(artifact.jar());
            var cached = store.find(artifact, binaryHash);
            if (cached.isPresent() && fresh(cached.get(), binaryHash)) {
                return false;
            }
            return SourceJarLocator.locate(artifact) == null;
        }

        private SourceArtifact prepareCached(ResolvedArtifact artifact, int javaVersion, FetchOutcome fetch) {
            if (artifact.reactor() || artifact.jar() == null) {
                return prepareOne(artifact, javaVersion, fetch);
            }
            String key = artifact.jar().toAbsolutePath().normalize() + "|" + javaVersion;
            SourceArtifact reused = preparedCache.get(key);
            if (reused != null) {
                return new SourceArtifact(artifact, reused.metadata(), reused.sourceRoot());
            }
            SourceArtifact created = prepareOne(artifact, javaVersion, fetch);
            preparedCache.putIfAbsent(key, created);
            return created;
        }

        private SourceArtifact prepareOne(ResolvedArtifact artifact, int javaVersion, FetchOutcome fetch) {
            try {
                if (artifact.reactor()) {
                    return SourceArtifact.reactor(artifact);
                }
                if (artifact.jar() == null || !Files.isRegularFile(artifact.jar())) {
                    return SourceArtifact.unavailable(artifact, "", "JAR 不存在");
                }
                if (!hasClasses(artifact.jar())) {
                    return new SourceArtifact(artifact, new SourceMetadata(
                            artifact.coordinate(), SourceType.ORIGINAL, "", "", null, null, SourceStatus.SKIPPED, "不包含 class", null
                    ), null);
                }
                String binaryHash = binaryHash(artifact.jar());
                var cached = store.find(artifact, binaryHash);
                if (cached.isPresent() && fresh(cached.get(), binaryHash)) {
                    Log.debug("命中缓存 " + artifact.coordinate());
                    return cached.get();
                }
                Path sourcesJar = SourceJarLocator.locate(artifact);
                if (sourcesJar == null && fetch.blocked()) {
                    return SourceArtifact.unavailable(artifact, binaryHash, "获取源码失败，未反编译: " + shorten(fetch.reason()));
                }
                if (sourcesJar != null) {
                    return publishSources(artifact, javaVersion, binaryHash, sourcesJar, !fetch.blocked());
                }
                return publishDecompiled(artifact, binaryHash);
            } catch (Exception ex) {
                Log.warn(artifact.coordinate() + " 准备失败: " + ex.getMessage());
                return SourceArtifact.unavailable(artifact, "", ex.getMessage());
            }
        }

        private String binaryHash(Path jar) {
            return binaryHashes.computeIfAbsent(jar.toAbsolutePath().normalize(),
                    path -> HashUtils.prefixed(HashUtils.sha256(path)));
        }

        private boolean hasClasses(Path jar) {
            return hasClassesCache.computeIfAbsent(jar.toAbsolutePath().normalize(), SourceProvider::inspectHasClasses);
        }
    }

    private SourceArtifact publishSources(ResolvedArtifact artifact, int javaVersion, String binaryHash, Path sourcesJar, boolean allowDecompileFill) {
        Path work = paths.tmp().resolve("src-" + UUID.randomUUID());
        Path extracted = work.resolve("sources");
        try {
            Files.createDirectories(extracted);
            int files = extractor.extractSources(sourcesJar, extracted);
            if (files == 0) {
                Fs.deleteRecursive(work);
                return allowDecompileFill
                        ? publishDecompiled(artifact, binaryHash)
                        : SourceArtifact.unavailable(artifact, binaryHash, "sources.jar 不包含 Java 源码");
            }
            SourceCoverageChecker.Coverage coverage = coverageChecker.check(artifact.jar(), extracted, javaVersion);
            if (coverage.ratio() >= 0.999) {
                return store.publish(artifact, metadata(artifact, SourceType.ORIGINAL, SourceStatus.COMPLETE, binaryHash,
                        HashUtils.prefixed(HashUtils.sha256(sourcesJar)), null, null, "ORIGINAL:" + HashUtils.sha256(sourcesJar)), extracted);
            }
            if (coverage.ratio() == 0) {
                Fs.deleteRecursive(work);
                return allowDecompileFill
                        ? publishDecompiled(artifact, binaryHash)
                        : SourceArtifact.unavailable(artifact, binaryHash, "sources.jar 未覆盖类文件");
            }
            SourceStatus status = SourceStatus.PARTIAL;
            if (allowDecompileFill) {
                Path decompiled = work.resolve("decompiled");
                decompiler.decompile(artifact.jar(), decompiled);
                fillMissing(artifact.jar(), extracted, decompiled, javaVersion);
                SourceCoverageChecker.Coverage after = coverageChecker.check(artifact.jar(), extracted, javaVersion);
                status = after.ratio() >= 0.999 ? SourceStatus.COMPLETE : SourceStatus.PARTIAL;
            }
            String strategy = "MIXED:" + HashUtils.sha256(sourcesJar) + ":" + DecompilerInfo.strategy();
            return store.publish(artifact, metadata(artifact, SourceType.MIXED, status, binaryHash,
                    HashUtils.prefixed(HashUtils.sha256(sourcesJar)), DecompilerInfo.NAME, DecompilerInfo.VERSION, strategy), extracted);
        } catch (IOException ex) {
            throw new JdepException("处理 sources.jar 失败: " + sourcesJar, ex);
        } finally {
            Fs.deleteRecursive(work);
        }
    }

    private SourceArtifact publishDecompiled(ResolvedArtifact artifact, String binaryHash) {
        Log.info("反编译 " + artifact.coordinate());
        Path work = paths.tmp().resolve("dec-" + UUID.randomUUID());
        Path output = work.resolve("sources");
        try {
            decompiler.decompile(artifact.jar(), output);
            if (!containsJava(output)) {
                return SourceArtifact.unavailable(artifact, binaryHash, "反编译未生成源码");
            }
            return store.publish(artifact, metadata(artifact, SourceType.DECOMPILED, SourceStatus.COMPLETE, binaryHash,
                    "", DecompilerInfo.NAME, DecompilerInfo.VERSION, DecompilerInfo.strategy() + ":" + binaryHash), output);
        } finally {
            Fs.deleteRecursive(work);
        }
    }

    private void fillMissing(Path binaryJar, Path sources, Path decompiled, int javaVersion) throws IOException {
        for (ClassEntry entry : inspector.inspect(binaryJar, javaVersion)) {
            if (entry.inner() || entry.moduleInfo()) {
                continue;
            }
            Path expected = sources.resolve(entry.sourceRelativePath());
            if (Files.isRegularFile(expected)) {
                continue;
            }
            Path from = decompiled.resolve(entry.sourceRelativePath());
            if (!Files.isRegularFile(from)) {
                continue;
            }
            Files.createDirectories(expected.getParent());
            Files.copy(from, expected, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean fresh(SourceArtifact cached, String binaryHash) {
        if (cached.metadata().sourceType() != SourceType.DECOMPILED) {
            return true;
        }
        String expected = SourceStore.cacheKey(binaryHash, DecompilerInfo.strategy() + ":" + binaryHash);
        return expected.equals(cached.metadata().cacheKey());
    }

    private static boolean inspectHasClasses(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.endsWith(".class") && !name.endsWith("module-info.class")) {
                    return true;
                }
            }
            return false;
        } catch (IOException ex) {
            return true;
        }
    }

    private static boolean containsJava(Path root) {
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (var walk = Files.walk(root)) {
            return walk.anyMatch(path -> path.toString().endsWith(".java"));
        } catch (IOException ex) {
            return false;
        }
    }

    private static SourceMetadata metadata(ResolvedArtifact artifact, SourceType type, SourceStatus status,
                                           String binaryHash, String sourceHash, String decompiler,
                                           String decompilerVersion, String strategy) {
        return new SourceMetadata(
                artifact.coordinate(),
                type,
                binaryHash,
                sourceHash,
                decompiler,
                decompilerVersion,
                status,
                null,
                SourceStore.cacheKey(binaryHash, strategy)
        );
    }

    private static String shorten(String reason) {
        if (reason == null || reason.isBlank()) {
            return "远程仓库访问失败";
        }
        String oneLine = reason.replace('\n', ' ').trim();
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "..." : oneLine;
    }
}

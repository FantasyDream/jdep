package io.jdep.linker;

import io.jdep.JdepException;
import io.jdep.config.JdepConfig;
import io.jdep.config.JdepPaths;
import io.jdep.model.CleanResult;
import io.jdep.model.ResolvedArtifact;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ViewArtifact;
import io.jdep.model.ViewManifest;
import io.jdep.store.Fs;
import io.jdep.store.HashUtils;
import io.jdep.store.MetadataFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class ProjectLinker {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    private final JdepPaths paths;
    private final JdepConfig config;

    public ProjectLinker(JdepPaths paths) {
        this(paths, JdepConfig.load(paths));
    }

    public ProjectLinker(JdepPaths paths, JdepConfig config) {
        this.paths = paths;
        this.config = config;
    }

    public void link(
            Path moduleDir,
            Path viewDir,
            String moduleName,
            String viewHash,
            String scope,
            String fastFingerprint,
            String pomFingerprint,
            List<String> lastMavenArgs,
            String lastJavaHome,
            String syncState,
            String lastTrigger,
            String lastError
    ) {
        Path normalizedModule = moduleDir.toAbsolutePath().normalize();
        Path normalizedView = viewDir.toAbsolutePath().normalize();
        Path link = normalizedModule.resolve(".dependency");
        ensureReplaceable(link);
        Path tmp = normalizedModule.resolve(".dependency.tmp-" + UUID.randomUUID());
        try {
            createDirLink(tmp, normalizedView);
            replaceLink(tmp, link);
        } catch (IOException ex) {
            deleteLinkQuietly(tmp);
            throw new JdepException("创建 .dependency 链接失败: " + link + "（Windows 需开发者模式或管理员权限）", ex);
        }
        Path record = projectRecordDir(normalizedModule);
        MetadataFiles.ProjectRecord projectRecord = new MetadataFiles.ProjectRecord(
                normalizedModule.toString(),
                moduleName,
                viewHash,
                Instant.now().toString(),
                scope,
                fastFingerprint,
                pomFingerprint,
                lastMavenArgs,
                lastJavaHome,
                syncState,
                lastTrigger,
                lastError
        );
        MetadataFiles.writeProject(record.resolve("project.json"), projectRecord);
    }

    public Optional<MetadataFiles.ProjectRecord> readRecord(Path moduleDir) {
        Path file = projectRecordDir(moduleDir.toAbsolutePath().normalize()).resolve("project.json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(MetadataFiles.readProject(file));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    public void updateSyncState(Path moduleDir, String moduleName, String state, String trigger, String error) {
        Path normalizedModule = moduleDir.toAbsolutePath().normalize();
        Path file = projectRecordDir(normalizedModule).resolve("project.json");
        Optional<MetadataFiles.ProjectRecord> existing = readRecord(normalizedModule);
        MetadataFiles.ProjectRecord next = existing
                .map(rec -> rec.withStatus(state, trigger, error, Instant.now().toString()))
                .orElseGet(() -> new MetadataFiles.ProjectRecord(
                        normalizedModule.toString(), moduleName, "", Instant.now().toString(),
                        null, null, null, List.of(), null, state, trigger, error
                ));
        try {
            MetadataFiles.writeProject(file, next);
        } catch (RuntimeException ignored) {
        }
    }

    public static String fastFingerprint(String scopeName, ResolvedModule module) {
        StringBuilder sb = new StringBuilder();
        sb.append(scopeName).append('|').append(module.javaVersion()).append('\n');
        for (ResolvedArtifact artifact : module.artifacts()) {
            long size = -1L;
            long mtime = -1L;
            if (!artifact.reactor() && artifact.jar() != null && Files.isRegularFile(artifact.jar())) {
                try {
                    size = Files.size(artifact.jar());
                    mtime = Files.getLastModifiedTime(artifact.jar()).toMillis();
                } catch (IOException ignored) {
                }
            }
            sb.append(artifact.groupId()).append(':')
                    .append(artifact.artifactId()).append(':')
                    .append(artifact.version()).append(':')
                    .append(artifact.classifier() == null ? "" : artifact.classifier()).append(':')
                    .append(artifact.scope() == null ? "compile" : artifact.scope()).append(':')
                    .append(artifact.reactor() ? "REACTOR" : (artifact.jar() == null ? "" : artifact.jar().toAbsolutePath().normalize()))
                    .append(':')
                    .append(size).append(':')
                    .append(mtime).append('\n');
        }
        return "sha256:" + HashUtils.sha256(sb.toString());
    }

    public boolean clean(Path moduleDir) {
        Path normalizedModule = moduleDir.toAbsolutePath().normalize();
        Path link = normalizedModule.resolve(".dependency");
        boolean removed = false;
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            ensureReplaceable(link);
            try {
                deleteLink(link);
                removed = true;
            } catch (IOException ex) {
                throw new JdepException("删除 .dependency 失败: " + link, ex);
            }
        }
        Fs.deleteQuietly(projectRecordDir(normalizedModule));
        return removed;
    }

    public CleanResult.GcStats gc() {
        Set<String> referencedViews = new HashSet<>();
        Set<Path> pendingSnapshots = new HashSet<>();
        int removedProjects = 0;
        if (Files.isDirectory(paths.projects())) {
            try (Stream<Path> dirs = Files.list(paths.projects())) {
                for (Path dir : dirs.toList()) {
                    String pendingPath = MetadataFiles.readPendingSnapshotPath(dir.resolve("pending.json"));
                    if (pendingPath != null) {
                        pendingSnapshots.add(Path.of(pendingPath).toAbsolutePath().normalize());
                    }
                    Path recordFile = dir.resolve("project.json");
                    if (!Files.isRegularFile(recordFile)) {
                        if (pendingPath == null && Fs.deleteQuietly(dir)) {
                            removedProjects++;
                        }
                        continue;
                    }
                    try {
                        MetadataFiles.ProjectRecord record = MetadataFiles.readProject(recordFile);
                        Path moduleDir = Path.of(record.modulePath());
                        LinkState state = state(moduleDir);
                        if (state.healthy() && state.target() != null) {
                            referencedViews.add(state.target().getFileName().toString());
                        } else if (!"RUNNING".equals(record.syncState()) && pendingPath == null && Fs.deleteQuietly(dir)) {
                            removedProjects++;
                        }
                    } catch (RuntimeException ex) {
                        if (pendingPath == null && Fs.deleteQuietly(dir)) {
                            removedProjects++;
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
        Set<String> liveCacheKeys = new HashSet<>();
        int removedViews = 0;
        if (Files.isDirectory(paths.views())) {
            try (Stream<Path> dirs = Files.list(paths.views())) {
                for (Path view : dirs.toList()) {
                    String name = view.getFileName().toString();
                    if (referencedViews.contains(name)) {
                        collectCacheKeys(view.resolve(".jdep").resolve("manifest.json"), liveCacheKeys);
                    } else if (Fs.deleteQuietly(view)) {
                        removedViews++;
                    }
                }
            } catch (IOException ignored) {
            }
        }
        int removedRepoEntries = gcRepository(liveCacheKeys);
        int removedLogs = gcLogs();
        int removedTmp = gcTmp(pendingSnapshots);
        int removedLocks = 0;
        if (Files.isDirectory(paths.locks())) {
            try (Stream<Path> locks = Files.list(paths.locks())) {
                for (Path lock : locks.toList()) {
                    if (tryDeleteIdleLock(lock)) {
                        removedLocks++;
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return new CleanResult.GcStats(removedViews, removedRepoEntries, removedProjects, removedLogs, removedTmp, removedLocks);
    }

    private int gcRepository(Set<String> liveCacheKeys) {
        if (!Files.isDirectory(paths.repository())) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(config.cache().repoUnusedTtlDays()));
        int removed = 0;
        try (Stream<Path> walk = Files.walk(paths.repository())) {
            List<Path> metaFiles = walk
                    .filter(p -> "metadata.json".equals(p.getFileName().toString()) && Files.isRegularFile(p))
                    .toList();
            for (Path metaFile : metaFiles) {
                Path entryDir = metaFile.getParent();
                String cacheKey = entryDir.getFileName().toString();
                if (liveCacheKeys.contains(cacheKey)) {
                    continue;
                }
                Instant lastUsed = resolveLastUsed(metaFile, entryDir);
                if (lastUsed.isBefore(cutoff) && Fs.deleteQuietly(entryDir)) {
                    removed++;
                    pruneEmptyParents(entryDir.getParent(), paths.repository());
                }
            }
        } catch (IOException ignored) {
        }
        return removed;
    }

    private int gcLogs() {
        if (!Files.isDirectory(paths.logs())) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(config.cache().logRetentionDays()));
        int removed = 0;
        try (Stream<Path> logs = Files.list(paths.logs())) {
            for (Path log : logs.toList()) {
                try {
                    if (Files.getLastModifiedTime(log).toInstant().isBefore(cutoff) && Fs.deleteQuietly(log)) {
                        removed++;
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return removed;
    }

    private int gcTmp(Set<Path> pendingSnapshots) {
        if (!Files.isDirectory(paths.tmp())) {
            return 0;
        }
        Instant freshCutoff = Instant.now().minus(Duration.ofMinutes(10));
        int removed = 0;
        try (Stream<Path> items = Files.list(paths.tmp())) {
            for (Path item : items.toList()) {
                Path normalized = item.toAbsolutePath().normalize();
                if (pendingSnapshots.contains(normalized)) {
                    continue;
                }
                String name = item.getFileName().toString();
                if (name.startsWith("resolved-")) {
                    try {
                        if (Files.getLastModifiedTime(item).toInstant().isAfter(freshCutoff)) {
                            continue;
                        }
                    } catch (IOException ignored) {
                    }
                }
                if (Fs.deleteQuietly(item)) {
                    removed++;
                }
            }
        } catch (IOException ignored) {
        }
        return removed;
    }

    private static Instant resolveLastUsed(Path metaFile, Path entryDir) {
        try {
            String lastUsedAt = MetadataFiles.readMetadata(metaFile).lastUsedAt();
            if (lastUsedAt != null && !lastUsedAt.isBlank()) {
                return Instant.parse(lastUsedAt);
            }
        } catch (RuntimeException ignored) {
        }
        try {
            return Files.getLastModifiedTime(entryDir).toInstant();
        } catch (IOException ex) {
            return Instant.now();
        }
    }

    private static void collectCacheKeys(Path manifestFile, Set<String> out) {
        if (!Files.isRegularFile(manifestFile)) {
            return;
        }
        try {
            ViewManifest manifest = MetadataFiles.readManifest(manifestFile);
            for (ViewArtifact artifact : manifest.artifacts()) {
                if (artifact.cacheKey() != null && !artifact.cacheKey().isBlank()) {
                    out.add(artifact.cacheKey());
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void pruneEmptyParents(Path dir, Path stopAt) {
        Path current = dir;
        Path stop = stopAt.toAbsolutePath().normalize();
        while (current != null && !current.toAbsolutePath().normalize().equals(stop)) {
            try (Stream<Path> entries = Files.list(current)) {
                if (entries.findAny().isPresent()) {
                    return;
                }
                Files.deleteIfExists(current);
                current = current.getParent();
            } catch (IOException ex) {
                return;
            }
        }
    }

    public void cleanAllCache() {
        Fs.deleteRecursive(paths.repository());
        Fs.deleteRecursive(paths.views());
        Fs.deleteRecursive(paths.projects());
        Fs.deleteRecursive(paths.tmp());
        Fs.deleteRecursive(paths.locks());
        Fs.deleteRecursive(paths.logs());
        paths.ensure();
    }

    public LinkState state(Path moduleDir) {
        Path link = moduleDir.toAbsolutePath().normalize().resolve(".dependency");
        if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            return new LinkState(link, null, false, false, "未链接");
        }
        if (!isLinkOrJunction(link)) {
            return new LinkState(link, null, true, false, "不是 JDep 链接");
        }
        try {
            Path target = resolveTarget(link);
            if (target == null) {
                return new LinkState(link, null, true, false, "损坏");
            }
            boolean managed = managed(target);
            boolean healthy = managed && Files.isDirectory(target) && Files.isRegularFile(target.resolve(".jdep").resolve("manifest.json"));
            String text = !managed ? "指向外部路径" : healthy ? "正常" : "损坏";
            return new LinkState(link, target, true, healthy, text);
        } catch (IOException ex) {
            return new LinkState(link, null, true, false, "无法读取链接");
        }
    }

    private void ensureReplaceable(Path link) {
        if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!isLinkOrJunction(link)) {
            throw new JdepException(".dependency 已存在且不是 JDep 管理的链接，拒绝覆盖: " + link);
        }
        try {
            Path target = resolveTarget(link);
            if (target != null && !managed(target)) {
                throw new JdepException(".dependency 指向非 JDep 视图，拒绝覆盖: " + target);
            }
        } catch (IOException ex) {
            throw new JdepException("无法读取 .dependency: " + link, ex);
        }
    }

    private void createDirLink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException ex) {
            if (!WINDOWS) {
                throw ex;
            }
            createWindowsJunction(link, target, ex);
        }
    }

    private static void createWindowsJunction(Path link, Path target, Exception cause) throws IOException {
        try {
            Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(10, TimeUnit.SECONDS);
            if (!finished || process.exitValue() != 0) {
                throw new IOException("mklink /J 失败", cause);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("创建目录 Junction 被中断", ex);
        }
    }

    private static void replaceLink(Path tmp, Path link) throws IOException {
        if (WINDOWS && Files.exists(link, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(link)) {
            deleteLink(link);
            Files.move(tmp, link);
            return;
        }
        try {
            Files.move(tmp, link, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
            Files.move(tmp, link, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteLink(Path link) throws IOException {
        Files.delete(link);
    }

    private static void deleteLinkQuietly(Path link) {
        try {
            Files.deleteIfExists(link);
        } catch (IOException ignored) {
        }
    }

    private static boolean isLinkOrJunction(Path link) {
        if (Files.isSymbolicLink(link)) {
            return true;
        }
        if (!WINDOWS) {
            return false;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(link, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isDirectory() && attrs.isOther();
        } catch (IOException ex) {
            return false;
        }
    }

    private static Path resolveTarget(Path link) throws IOException {
        if (Files.isSymbolicLink(link)) {
            Path target = Files.readSymbolicLink(link);
            Path absolute = target.isAbsolute() ? target : link.getParent().resolve(target);
            return absolute.normalize();
        }
        try {
            return link.toRealPath();
        } catch (IOException ex) {
            return null;
        }
    }

    public Path projectRecordDir(Path normalizedModule) {
        return paths.projects().resolve(HashUtils.sha256(normalizedModule.toString()).substring(0, 16));
    }

    private boolean managed(Path target) {
        Path views = paths.views().toAbsolutePath().normalize();
        return target.normalize().startsWith(views);
    }

    private static boolean tryDeleteIdleLock(Path lock) {
        if (!Files.isRegularFile(lock)) {
            return false;
        }
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.WRITE);
             FileLock fileLock = channel.tryLock()) {
            if (fileLock == null) {
                return false;
            }
            return Files.deleteIfExists(lock);
        } catch (OverlappingFileLockException | IOException ex) {
            return false;
        }
    }

    public record LinkState(Path link, Path target, boolean present, boolean healthy, String text) {
    }
}

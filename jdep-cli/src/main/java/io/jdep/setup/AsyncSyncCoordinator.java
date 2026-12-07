package io.jdep.setup;

import io.jdep.JdepService;
import io.jdep.Log;
import io.jdep.config.JdepPaths;
import io.jdep.linker.ProjectLinker;
import io.jdep.model.ClasspathType;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedSnapshot;
import io.jdep.model.SyncResult;
import io.jdep.resolver.PomModules;
import io.jdep.resolver.maven.MavenExecutor;
import io.jdep.resolver.maven.MavenInvocation;
import io.jdep.resolver.snapshot.SnapshotBuildSystem;
import io.jdep.store.Fs;
import io.jdep.store.HashUtils;
import io.jdep.store.MetadataFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public final class AsyncSyncCoordinator {
    private AsyncSyncCoordinator() {
    }

    public static int runFromResolved(Path snapshotFile, boolean autoMode, boolean force) {
        JdepPaths paths = JdepPaths.resolve();
        paths.ensure();
        Path normalized = snapshotFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            Log.warn("快照文件不存在: " + normalized);
            return 1;
        }
        ResolvedSnapshot snapshot = MetadataFiles.readSnapshot(normalized);
        if (snapshot.modules().isEmpty()) {
            Fs.deleteQuietly(normalized);
            return 0;
        }
        Path root = Path.of(snapshot.projectRoot()).toAbsolutePath().normalize();
        String projectHash = HashUtils.sha256(root.toString()).substring(0, 16);
        Path lockFile = paths.locks().resolve("auto-" + projectHash + ".lock");
        Path pendingFile = paths.projects().resolve(projectHash).resolve("pending.json");

        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                MetadataFiles.writePending(pendingFile, normalized.toString(), Instant.now().toString());
                Log.info("已有后台同步在运行，已合并快照排队: " + normalized.getFileName());
                return 0;
            }
            try (lock) {
                Path currentPath = normalized;
                ResolvedSnapshot currentSnapshot = snapshot;
                int exitCode = 0;
                while (currentSnapshot != null) {
                    int code = syncSingleSnapshot(paths, currentSnapshot, autoMode, force);
                    if (code != 0) {
                        exitCode = code;
                    }
                    Fs.deleteQuietly(currentPath);
                    String nextPathText = MetadataFiles.readPendingSnapshotPath(pendingFile);
                    if (nextPathText == null) {
                        break;
                    }
                    Fs.deleteQuietly(pendingFile);
                    Path nextPath = Path.of(nextPathText).toAbsolutePath().normalize();
                    if (!Files.isRegularFile(nextPath)) {
                        break;
                    }
                    currentPath = nextPath;
                    currentSnapshot = MetadataFiles.readSnapshot(currentPath);
                }
                if (autoMode) {
                    try {
                        new ProjectLinker(paths).gc();
                    } catch (RuntimeException ignored) {
                    }
                }
                return exitCode;
            }
        } catch (IOException ex) {
            Log.warn("获取同步锁失败: " + ex.getMessage());
            return 1;
        }
    }

    private static int syncSingleSnapshot(JdepPaths paths, ResolvedSnapshot snapshot, boolean autoMode, boolean force) {
        ProjectLinker linker = new ProjectLinker(paths);
        String trigger = snapshot.trigger() == null || snapshot.trigger().isBlank() ? "maven-ext" : snapshot.trigger();
        for (ResolvedSnapshot.SnapshotModule mod : snapshot.modules()) {
            linker.updateSyncState(Path.of(mod.baseDir()), mod.artifactId(), "RUNNING", trigger, null);
        }
        try {
            ClasspathType scope = parseScope(snapshot.modules().get(0).scope());
            ProjectContext context = new ProjectContext(
                    Path.of(snapshot.projectRoot()),
                    scope,
                    snapshot.activeProfiles(),
                    snapshot.offline(),
                    force,
                    null,
                    List.of(),
                    false,
                    autoMode
            );
            JdepService service = JdepService.createWithBuildSystem(
                    new SnapshotBuildSystem(snapshot, new MavenExecutor()), paths);
            SyncResult result = service.syncSnapshot(context, snapshot);
            return result.partial() ? 2 : 0;
        } catch (RuntimeException ex) {
            for (ResolvedSnapshot.SnapshotModule mod : snapshot.modules()) {
                linker.updateSyncState(Path.of(mod.baseDir()), mod.artifactId(), "FAILED", trigger, ex.getMessage());
            }
            if (autoMode) {
                Log.warn("自动同步失败: " + ex.getMessage());
                return 1;
            }
            throw ex;
        }
    }

    public static int runIfChanged(Path projectDir, String moduleFilter, ClasspathType scope,
                                   List<String> profiles, boolean offline, boolean force,
                                   List<String> mavenArgs, boolean strictMaven, boolean autoMode) {
        JdepPaths paths = JdepPaths.resolve();
        paths.ensure();
        Path localRepo = MavenInvocation.localRepository(mavenArgs, projectDir);
        List<String> effectiveProfiles = new java.util.ArrayList<>(profiles);
        effectiveProfiles.addAll(MavenInvocation.readMavenConfig(projectDir));
        PomModules.Selection selection = PomModules.select(projectDir, moduleFilter, effectiveProfiles, localRepo);
        String currentPomFp = PomFingerprint.compute(selection.root());

        ProjectLinker linker = new ProjectLinker(paths);
        boolean allUpToDate = true;
        MetadataFiles.ProjectRecord sampleRecord = null;
        for (ModuleDescriptor mod : selection.targets()) {
            ProjectLinker.LinkState state = linker.state(mod.baseDir());
            Optional<MetadataFiles.ProjectRecord> recOpt = linker.readRecord(mod.baseDir());
            if (!state.healthy() || recOpt.isEmpty()) {
                allUpToDate = false;
                break;
            }
            MetadataFiles.ProjectRecord rec = recOpt.get();
            if (sampleRecord == null) {
                sampleRecord = rec;
            }
            if ("FAILED".equals(rec.syncState())
                    || rec.pomFingerprint() == null
                    || !rec.pomFingerprint().equals(currentPomFp)) {
                allUpToDate = false;
                break;
            }
        }
        if (allUpToDate && !force) {
            return 0;
        }

        String projectHash = HashUtils.sha256(selection.root().toString()).substring(0, 16);
        Path lockFile = paths.locks().resolve("auto-" + projectHash + ".lock");
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock == null) {
                return 0;
            }
            ClasspathType effectiveScope = scope;
            List<String> effectiveArgs = mavenArgs;
            if (effectiveArgs.isEmpty() && sampleRecord != null && !sampleRecord.lastMavenArgs().isEmpty()) {
                effectiveArgs = sampleRecord.lastMavenArgs();
            }
            if (sampleRecord != null && sampleRecord.scope() != null && scope == ClasspathType.COMPILE) {
                effectiveScope = parseScope(sampleRecord.scope());
            }
            ProjectContext context = new ProjectContext(
                    selection.root(),
                    effectiveScope,
                    profiles,
                    offline || MavenInvocation.hasFlag(effectiveArgs, "-o", "--offline"),
                    force,
                    moduleFilter,
                    effectiveArgs,
                    strictMaven,
                    autoMode
            );
            for (ModuleDescriptor mod : selection.targets()) {
                linker.updateSyncState(mod.baseDir(), mod.artifactId(), "RUNNING", autoMode ? "git-hook" : "if-changed", null);
            }
            try {
                SyncResult result = JdepService.create().sync(context, autoMode ? "git-hook" : "if-changed");
                return result.partial() ? 2 : 0;
            } catch (RuntimeException ex) {
                for (ModuleDescriptor mod : selection.targets()) {
                    linker.updateSyncState(mod.baseDir(), mod.artifactId(), "FAILED", autoMode ? "git-hook" : "if-changed", ex.getMessage());
                }
                if (autoMode) {
                    Log.warn("触发同步失败: " + ex.getMessage());
                    return 1;
                }
                throw ex;
            }
        } catch (IOException ex) {
            return 1;
        }
    }

    private static ClasspathType parseScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return ClasspathType.COMPILE;
        }
        try {
            return ClasspathType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return ClasspathType.COMPILE;
        }
    }
}

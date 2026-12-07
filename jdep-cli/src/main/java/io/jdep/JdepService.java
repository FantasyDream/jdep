package io.jdep;

import io.jdep.config.JdepConfig;
import io.jdep.config.JdepPaths;
import io.jdep.linker.IgnoreChecker;
import io.jdep.linker.ProjectLinker;
import io.jdep.model.ClasspathView;
import io.jdep.model.CleanResult;
import io.jdep.model.FetchOutcome;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ModuleSyncResult;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ResolvedProject;
import io.jdep.model.ResolvedSnapshot;
import io.jdep.model.SourceArtifact;
import io.jdep.model.StatusResult;
import io.jdep.model.SyncResult;
import io.jdep.model.ViewArtifact;
import io.jdep.model.ViewManifest;
import io.jdep.resolver.BuildSystem;
import io.jdep.resolver.maven.MavenBuildSystem;
import io.jdep.resolver.maven.MavenExecutor;
import io.jdep.resolver.maven.MavenInvocation;
import io.jdep.setup.PomFingerprint;
import io.jdep.source.SourceCoverageChecker;
import io.jdep.source.SourceProvider;
import io.jdep.source.ZipExtractor;
import io.jdep.source.decompiler.VineflowerDecompiler;
import io.jdep.store.MetadataFiles;
import io.jdep.store.SourceStore;
import io.jdep.view.ClassFileInspector;
import io.jdep.view.ClasspathViewBuilder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class JdepService {
    private final BuildSystem buildSystem;
    private final SourceProvider sources;
    private final ClasspathViewBuilder views;
    private final ProjectLinker linker;
    private final IgnoreChecker ignoreChecker;

    public JdepService(BuildSystem buildSystem, SourceProvider sources, ClasspathViewBuilder views,
                       ProjectLinker linker, IgnoreChecker ignoreChecker) {
        this.buildSystem = buildSystem;
        this.sources = sources;
        this.views = views;
        this.linker = linker;
        this.ignoreChecker = ignoreChecker;
    }

    public static JdepService create() {
        JdepPaths paths = JdepPaths.resolve();
        paths.ensure();
        return createWithBuildSystem(new MavenBuildSystem(new MavenExecutor()), paths);
    }

    public static JdepService createWithBuildSystem(BuildSystem buildSystem, JdepPaths paths) {
        paths.ensure();
        JdepConfig config = JdepConfig.load(paths);
        ClassFileInspector inspector = new ClassFileInspector();
        SourceStore store = new SourceStore(paths);
        return new JdepService(
                buildSystem,
                new SourceProvider(paths, config, store, new ZipExtractor(config),
                        new SourceCoverageChecker(inspector), new VineflowerDecompiler(), inspector),
                new ClasspathViewBuilder(paths, inspector),
                new ProjectLinker(paths, config),
                new IgnoreChecker()
        );
    }

    public SyncResult sync(ProjectContext context) {
        return sync(context, "manual");
    }

    public SyncResult sync(ProjectContext context, String trigger) {
        long started = System.nanoTime();
        ResolvedProject project = buildSystem.resolve(context);
        SourceProvider.Session session = sources.newSession();
        FetchOutcome fetch = session.prefetch(buildSystem, project, context);
        String pomFingerprint = PomFingerprint.compute(project.root());
        List<String> persistedArgs = MavenInvocation.sanitizeForPersistence(context.mavenArgs());
        String javaHome = System.getenv("JAVA_HOME");
        List<ModuleSyncResult> results = new ArrayList<>();
        for (ResolvedModule module : project.modules()) {
            List<SourceArtifact> prepared = session.prepare(module, fetch);
            ClasspathView view = views.build(module, prepared, context.scope(), context.force());
            String fastFp = ProjectLinker.fastFingerprint(context.scope().name(), module);
            linker.link(
                    module.baseDir(), view.path(), module.artifactId(), view.classpathHash(),
                    context.scope().name(), fastFp, pomFingerprint, persistedArgs, javaHome,
                    "IDLE", trigger, null
            );
            results.add(summarize(module, view));
        }
        double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
        IgnoreChecker.IgnoreStatus ignore = checkModuleIgnores(
                results.stream().map(ModuleSyncResult::moduleDir).toList(), context.projectDir());
        return new SyncResult(results, seconds, ignore);
    }

    public SyncResult syncSnapshot(ProjectContext context, ResolvedSnapshot snapshot) {
        long started = System.nanoTime();
        ResolvedProject project = buildSystem.resolve(context);
        SourceProvider.Session session = sources.newSession();
        FetchOutcome fetch = session.prefetch(buildSystem, project, context);

        Map<String, ResolvedSnapshot.SnapshotModule> snapByDir = new LinkedHashMap<>();
        for (ResolvedSnapshot.SnapshotModule m : snapshot.modules()) {
            snapByDir.put(Path.of(m.baseDir()).toAbsolutePath().normalize().toString(), m);
        }
        String fallbackPomFp = PomFingerprint.compute(project.root());
        List<String> persistedArgs = snapshotPersistedArgs(snapshot);
        String trigger = snapshot.trigger() == null || snapshot.trigger().isBlank() ? "maven-ext" : snapshot.trigger();

        List<ModuleSyncResult> results = new ArrayList<>();
        for (ResolvedModule module : project.modules()) {
            List<SourceArtifact> prepared = session.prepare(module, fetch);
            ClasspathView view = views.build(module, prepared, context.scope(), context.force());
            ResolvedSnapshot.SnapshotModule snapMod = snapByDir.get(module.baseDir().toAbsolutePath().normalize().toString());
            String fastFp = snapMod != null && snapMod.fastFingerprint() != null
                    ? snapMod.fastFingerprint()
                    : ProjectLinker.fastFingerprint(context.scope().name(), module);
            String pomFp = snapMod != null && snapMod.pomFingerprint() != null
                    ? snapMod.pomFingerprint()
                    : fallbackPomFp;
            linker.link(
                    module.baseDir(), view.path(), module.artifactId(), view.classpathHash(),
                    context.scope().name(), fastFp, pomFp, persistedArgs, snapshot.javaHome(),
                    "IDLE", trigger, null
            );
            results.add(summarize(module, view));
        }
        double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
        IgnoreChecker.IgnoreStatus ignore = checkModuleIgnores(
                results.stream().map(ModuleSyncResult::moduleDir).toList(), context.projectDir());
        return new SyncResult(results, seconds, ignore);
    }

    public StatusResult status(Path projectDir, String module) {
        List<ModuleDescriptor> targets = buildSystem.discover(projectDir, module);
        List<StatusResult.ModuleStatus> statuses = new ArrayList<>();
        for (ModuleDescriptor item : targets) {
            ProjectLinker.LinkState state = linker.state(item.baseDir());
            Optional<MetadataFiles.ProjectRecord> record = linker.readRecord(item.baseDir());
            String syncState = record.map(MetadataFiles.ProjectRecord::syncState).orElse(null);
            String lastTrigger = record.map(MetadataFiles.ProjectRecord::lastTrigger).orElse(null);
            String lastError = record.map(MetadataFiles.ProjectRecord::lastError).orElse(null);
            if (!state.healthy()) {
                statuses.add(new StatusResult.ModuleStatus(
                        item.artifactId(), item.baseDir(), state, null, 0, 0, 0, 0, 0,
                        syncState, lastTrigger, lastError
                ));
                continue;
            }
            ViewManifest manifest = MetadataFiles.readManifest(state.target().resolve(".jdep").resolve("manifest.json"));
            Counts counts = counts(manifest);
            statuses.add(new StatusResult.ModuleStatus(
                    item.artifactId(), item.baseDir(), state, manifest,
                    counts.original, counts.decompiled, counts.mixed, counts.unavailable, counts.reactor,
                    syncState, lastTrigger, lastError
            ));
        }
        return new StatusResult(buildSystem.name(), statuses,
                checkModuleIgnores(targets.stream().map(ModuleDescriptor::baseDir).toList(), projectDir));
    }

    public CleanResult clean(Path projectDir, String module, boolean gc, boolean all) {
        List<CleanResult.ModuleClean> cleaned = new ArrayList<>();
        if (!gc || all) {
            List<ModuleDescriptor> targets = discoverForClean(projectDir, module, all);
            for (ModuleDescriptor item : targets) {
                boolean removed = linker.clean(item.baseDir());
                cleaned.add(new CleanResult.ModuleClean(item.artifactId(), item.baseDir().resolve(".dependency"), removed));
            }
        }
        if (all) {
            linker.cleanAllCache();
            return new CleanResult(cleaned, null, true);
        }
        CleanResult.GcStats gcStats = gc ? linker.gc() : null;
        return new CleanResult(cleaned, gcStats, false);
    }

    public IgnoreChecker.IgnoreStatus checkIgnore(Path projectDir) {
        return ignoreChecker.check(projectDir);
    }

    private IgnoreChecker.IgnoreStatus checkModuleIgnores(List<Path> modules, Path projectDir) {
        IgnoreChecker.IgnoreStatus last = null;
        for (Path module : modules) {
            last = ignoreChecker.check(module);
            if (!last.ignored()) {
                return last;
            }
        }
        return last == null ? ignoreChecker.check(projectDir) : last;
    }

    private List<ModuleDescriptor> discoverForClean(Path projectDir, String module, boolean tolerateMissingProject) {
        try {
            return buildSystem.discover(projectDir, module);
        } catch (JdepException ex) {
            if (tolerateMissingProject) {
                return List.of();
            }
            throw ex;
        }
    }

    private static List<String> snapshotPersistedArgs(ResolvedSnapshot snapshot) {
        List<String> args = new ArrayList<>();
        if (snapshot.activeProfiles() != null && !snapshot.activeProfiles().isEmpty()) {
            args.add("-P");
            args.add(String.join(",", snapshot.activeProfiles()));
        }
        if (snapshot.userSettingsFile() != null && !snapshot.userSettingsFile().isBlank()) {
            args.add("-s");
            args.add(snapshot.userSettingsFile());
        }
        if (snapshot.globalSettingsFile() != null && !snapshot.globalSettingsFile().isBlank()) {
            args.add("-gs");
            args.add(snapshot.globalSettingsFile());
        }
        if (snapshot.localRepository() != null && !snapshot.localRepository().isBlank()) {
            args.add("-Dmaven.repo.local=" + snapshot.localRepository());
        }
        if (snapshot.offline()) {
            args.add("-o");
        }
        return args;
    }

    private static ModuleSyncResult summarize(ResolvedModule module, ClasspathView view) {
        Counts counts = counts(view.manifest());
        List<String> failures = new ArrayList<>();
        for (ViewArtifact artifact : view.manifest().artifacts()) {
            if ("FAILED".equals(artifact.status()) || "UNAVAILABLE".equals(artifact.sourceType())) {
                failures.add(artifact.coordinate() + "  " + (artifact.reason() == null ? artifact.status() : artifact.reason()));
            }
        }
        return new ModuleSyncResult(module.artifactId(), module.baseDir(), module.baseDir().resolve(".dependency"),
                view, counts.original, counts.decompiled, counts.mixed, counts.unavailable, counts.reactor, failures);
    }

    private static Counts counts(ViewManifest manifest) {
        Counts counts = new Counts();
        for (ViewArtifact artifact : manifest.artifacts()) {
            switch (artifact.sourceType()) {
                case "ORIGINAL" -> counts.original++;
                case "DECOMPILED" -> counts.decompiled++;
                case "MIXED" -> counts.mixed++;
                case "UNAVAILABLE" -> counts.unavailable++;
                case "REACTOR" -> counts.reactor++;
                default -> {
                }
            }
        }
        return counts;
    }

    private static final class Counts {
        private int original;
        private int decompiled;
        private int mixed;
        private int unavailable;
        private int reactor;
    }
}

package io.jdep.resolver.snapshot;

import io.jdep.Log;
import io.jdep.model.FetchOutcome;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedArtifact;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ResolvedProject;
import io.jdep.model.ResolvedSnapshot;
import io.jdep.resolver.BuildSystem;
import io.jdep.resolver.maven.MavenDependencyResolver;
import io.jdep.resolver.maven.MavenExecutor;
import io.jdep.resolver.maven.MavenInvocation;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class SnapshotBuildSystem implements BuildSystem {
    private static final Pattern TRANSIENT = Pattern.compile(
            "(?i)(Could not transfer|authentication|Unauthorized|status code: 401|status code: 403|Connection (refused|timed out|reset)|Unknown host|PKIX|Non-resolvable|Read timed out|Operation timed out|SSLHandshake|Connect timed out)");
    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    private final ResolvedSnapshot snapshot;
    private final MavenExecutor executor;

    public SnapshotBuildSystem(ResolvedSnapshot snapshot, MavenExecutor executor) {
        this.snapshot = snapshot;
        this.executor = executor;
    }

    @Override
    public String name() {
        return "Maven(Snapshot)";
    }

    @Override
    public List<ModuleDescriptor> discover(Path projectDir, String moduleFilter) {
        List<ModuleDescriptor> list = new ArrayList<>();
        for (ResolvedSnapshot.SnapshotModule m : snapshot.modules()) {
            if (moduleFilter != null && !moduleFilter.isBlank() && !m.artifactId().equals(moduleFilter)) {
                continue;
            }
            list.add(new ModuleDescriptor(
                    m.groupId(), m.artifactId(), "jar", Path.of(m.baseDir()), m.javaVersion(), true));
        }
        return list;
    }

    @Override
    public ResolvedProject resolve(ProjectContext context) {
        Path root = Path.of(snapshot.projectRoot()).toAbsolutePath().normalize();
        List<ResolvedModule> modules = new ArrayList<>();
        for (ResolvedSnapshot.SnapshotModule m : snapshot.modules()) {
            if (context.module() != null && !context.module().isBlank() && !m.artifactId().equals(context.module())) {
                continue;
            }
            List<ResolvedArtifact> artifacts = new ArrayList<>(m.artifacts().size());
            for (ResolvedSnapshot.SnapshotArtifact a : m.artifacts()) {
                Path jar = a.jar() == null || a.jar().isBlank() ? null : Path.of(a.jar()).toAbsolutePath().normalize();
                artifacts.add(new ResolvedArtifact(
                        a.groupId(), a.artifactId(), a.version(),
                        a.classifier() == null ? "" : a.classifier(),
                        a.type() == null || a.type().isBlank() ? "jar" : a.type(),
                        a.scope() == null || a.scope().isBlank() ? "compile" : a.scope(),
                        jar, a.reactor()
                ));
            }
            modules.add(new ResolvedModule(
                    m.groupId(), m.artifactId(), Path.of(m.baseDir()).toAbsolutePath().normalize(),
                    m.javaVersion(), artifacts
            ));
        }
        return new ResolvedProject(root, modules);
    }

    @Override
    public FetchOutcome fetchSources(ResolvedProject project, ProjectContext context) {
        if (snapshot.offline() || context.offline()) {
            return FetchOutcome.skipped();
        }
        List<Path> moduleDirs = new ArrayList<>();
        Set<String> reactor = new LinkedHashSet<>();
        for (ResolvedModule module : project.modules()) {
            moduleDirs.add(module.baseDir());
            reactor.add(module.groupId() + ":" + module.artifactId());
        }
        List<String> args = buildSourceArgs(project.root(), moduleDirs, context);
        Log.info("下载缺失的 sources");
        MavenExecutor.MavenResult result = executor.run(
                project.root(), args, TIMEOUT, snapshot.javaHome(), snapshot.mavenExecutable());
        if (result.ok()) {
            return new FetchOutcome(true, false, null);
        }
        if (MavenDependencyResolver.missingReactorArtifact(result.output(), reactor) && snapshot.localRepository() != null) {
            MavenDependencyResolver.clearMissingReactorArtifacts(
                    result.output(), reactor, Path.of(snapshot.localRepository()));
        }
        String tail = MavenExecutor.tail(result.output());
        boolean blocked = TRANSIENT.matcher(result.output()).find();
        if (blocked) {
            Log.warn("下载源码失败，已跳过反编译");
        } else {
            Log.warn("下载源码未完成，缺失源码将反编译");
        }
        return new FetchOutcome(true, blocked, tail);
    }

    private List<String> buildSourceArgs(Path root, List<Path> moduleDirs, ProjectContext context) {
        List<String> args = new ArrayList<>();
        args.add("-B");
        args.add("-Djdep.skip=true");
        args.add("-f");
        args.add(root.resolve("pom.xml").toString());
        if (snapshot.localRepository() != null && !snapshot.localRepository().isBlank()) {
            args.add("-Dmaven.repo.local=" + snapshot.localRepository());
        }
        if (snapshot.userSettingsFile() != null && !snapshot.userSettingsFile().isBlank()) {
            args.add("-s");
            args.add(snapshot.userSettingsFile());
        }
        if (snapshot.globalSettingsFile() != null && !snapshot.globalSettingsFile().isBlank()) {
            args.add("-gs");
            args.add(snapshot.globalSettingsFile());
        }
        if (snapshot.activeProfiles() != null && !snapshot.activeProfiles().isEmpty()) {
            args.add("-P");
            args.add(String.join(",", snapshot.activeProfiles()));
        }
        List<String> selected = new ArrayList<>();
        for (Path moduleDir : moduleDirs) {
            String relative = root.relativize(moduleDir.toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (!relative.isBlank() && !".".equals(relative)) {
                selected.add(relative);
            }
        }
        if (!selected.isEmpty()) {
            args.add("-pl");
            args.add(String.join(",", selected));
        }
        args.add(MavenInvocation.PLUGIN + "resolve-sources");
        args.add("-DincludeScope=" + context.scope().mavenIncludeScope());
        args.add("-DexcludeReactor=true");
        args.add("-Dsilent=true");
        return args;
    }
}

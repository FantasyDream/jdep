package io.jdep.resolver.maven;

import io.jdep.Log;
import io.jdep.model.FetchOutcome;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ResolvedProject;
import io.jdep.resolver.BuildSystem;
import io.jdep.resolver.PomModules;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class MavenBuildSystem implements BuildSystem {
    private static final Pattern TRANSIENT = Pattern.compile(
            "(?i)(Could not transfer|authentication|Unauthorized|status code: 401|status code: 403|Connection (refused|timed out|reset)|Unknown host|PKIX|Non-resolvable|Read timed out|Operation timed out|SSLHandshake|Connect timed out)");
    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    private final MavenExecutor executor;
    private final MavenDependencyResolver resolver;

    public MavenBuildSystem(MavenExecutor executor) {
        this.executor = executor;
        this.resolver = new MavenDependencyResolver(executor);
    }

    @Override
    public String name() {
        return "Maven";
    }

    @Override
    public List<ModuleDescriptor> discover(Path projectDir, String moduleFilter) {
        Path repo = MavenInvocation.localRepository(List.of(), projectDir);
        return PomModules.select(projectDir, moduleFilter, List.of(), repo).targets();
    }

    @Override
    public ResolvedProject resolve(ProjectContext context) {
        return resolver.resolve(context);
    }

    @Override
    public FetchOutcome fetchSources(ResolvedProject project, ProjectContext context) {
        if (MavenInvocation.effectiveOffline(context)) {
            return FetchOutcome.skipped();
        }
        List<Path> moduleDirs = new ArrayList<>();
        Set<String> reactor = new LinkedHashSet<>();
        for (ResolvedModule module : project.modules()) {
            moduleDirs.add(module.baseDir());
            reactor.add(module.groupId() + ":" + module.artifactId());
        }
        List<String> args = sourceArgs(project.root(), moduleDirs, context, false);
        Log.info("下载缺失的 sources");
        MavenExecutor.MavenResult result = executor.run(project.root(), args, TIMEOUT);
        if (!result.ok() && MavenDependencyResolver.missingReactorArtifact(result.output(), reactor)) {
            Path localRepo = MavenInvocation.localRepository(context.mavenArgs(), project.root());
            MavenDependencyResolver.clearMissingReactorArtifacts(result.output(), reactor, localRepo);
            Log.info("下载源码需要 reactor 产物，正在打包后重试");
            result = executor.run(project.root(), sourceArgs(project.root(), moduleDirs, context, true), TIMEOUT);
        }
        if (result.ok()) {
            return new FetchOutcome(true, false, null);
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

    private static List<String> sourceArgs(Path root, List<Path> moduleDirs, ProjectContext context, boolean packageFirst) {
        List<String> args = MavenInvocation.buildArgs(root, moduleDirs, context, packageFirst);
        args.add(MavenInvocation.PLUGIN + "resolve-sources");
        args.add("-DincludeScope=" + context.scope().mavenIncludeScope());
        args.add("-DexcludeReactor=true");
        args.add("-Dsilent=true");
        return args;
    }
}

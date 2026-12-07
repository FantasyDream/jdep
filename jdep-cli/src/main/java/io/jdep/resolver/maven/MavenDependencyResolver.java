package io.jdep.resolver.maven;

import io.jdep.JdepException;
import io.jdep.Log;
import io.jdep.model.ClasspathType;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedArtifact;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ResolvedProject;
import io.jdep.resolver.PomModules;
import io.jdep.resolver.PomModules.Selection;
import io.jdep.store.Fs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MavenDependencyResolver {
    private static final Pattern ARTIFACT_LINE = Pattern.compile("^(.*):(compile|provided|runtime|test|system|import):(.+)$");
    private static final Pattern MISSING_JAR = Pattern.compile("([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+):jar:([A-Za-z0-9_.-]+)");
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;]*m");
    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    private final MavenExecutor executor;

    public MavenDependencyResolver(MavenExecutor executor) {
        this.executor = executor;
    }

    public ResolvedProject resolve(ProjectContext context) {
        Path start = MavenInvocation.effectiveStart(context.projectDir(), context.mavenArgs());
        Path initialRepo = MavenInvocation.localRepository(context.mavenArgs(), start);
        List<String> initialProfiles = MavenInvocation.effectiveProfiles(context, start);
        Selection selection = PomModules.select(start, context.module(), initialProfiles, initialRepo);
        Path localRepo = MavenInvocation.localRepository(context.mavenArgs(), selection.root());
        List<String> profiles = MavenInvocation.effectiveProfiles(context, selection.root());
        if (!localRepo.equals(initialRepo) || !profiles.equals(initialProfiles)) {
            selection = PomModules.select(start, context.module(), profiles, localRepo);
        }
        Optional<ResolvedProject> fast = LocalPomResolver.tryResolve(context, selection, localRepo);
        if (fast.isPresent()) {
            return fast.get();
        }
        Set<String> reactor = new LinkedHashSet<>();
        for (ModuleDescriptor module : selection.all()) {
            reactor.add(module.identity());
        }
        Log.info("解析依赖");
        List<Path> moduleDirs = new ArrayList<>();
        for (ModuleDescriptor module : selection.targets()) {
            moduleDirs.add(module.baseDir());
        }
        String invocation = UUID.randomUUID().toString();
        String listOutput = "target/jdep-list-" + invocation + ".txt";
        String classpathOutput = "target/jdep-classpath-" + invocation + ".txt";
        List<ResolvedModule> modules = new ArrayList<>();
        try {
            MavenExecutor.MavenResult result = executor.run(
                    selection.root(),
                    resolutionArgs(selection.root(), moduleDirs, context, false, listOutput, classpathOutput),
                    TIMEOUT
            );
            if (!result.ok() && missingReactorArtifact(result.output(), reactor)) {
                clearMissingReactorArtifacts(result.output(), reactor, localRepo);
                Log.info("依赖解析需要 reactor 产物，正在打包后重试");
                result = executor.run(
                        selection.root(),
                        resolutionArgs(selection.root(), moduleDirs, context, true, listOutput, classpathOutput),
                        TIMEOUT
                );
            }
            if (!result.ok()) {
                throw new JdepException("解析依赖失败\n" + MavenExecutor.tail(result.output()) + "\n" + MavenExecutor.MVN_ARGS_HINT);
            }
            for (ModuleDescriptor module : selection.targets()) {
                Path listFile = module.baseDir().resolve(listOutput);
                Path classpathFile = module.baseDir().resolve(classpathOutput);
                List<ResolvedArtifact> ordered = order(parseList(listFile, context.scope(), reactor), parseClasspath(classpathFile));
                int javaVersion = module.javaVersionExplicit()
                        ? module.javaVersion()
                        : PomModules.resolveJavaVersion(module.baseDir(), module.javaVersion(), localRepo);
                Log.info(module.artifactId() + " 解析到 " + ordered.size() + " 个依赖");
                modules.add(new ResolvedModule(module.groupId(), module.artifactId(), module.baseDir(), javaVersion, ordered));
            }
        } finally {
            Set<Path> outputDirs = new LinkedHashSet<>();
            outputDirs.add(selection.root());
            for (ModuleDescriptor module : selection.all()) {
                outputDirs.add(module.baseDir());
            }
            for (Path dir : outputDirs) {
                Fs.deleteQuietly(dir.resolve(listOutput));
                Fs.deleteQuietly(dir.resolve(classpathOutput));
            }
        }
        return new ResolvedProject(selection.root(), modules);
    }

    private static List<String> resolutionArgs(Path root, List<Path> modules, ProjectContext context,
                                               boolean packageFirst, String listOutput, String classpathOutput) {
        List<String> args = MavenInvocation.buildArgs(root, modules, context, packageFirst);
        args.add(MavenInvocation.PLUGIN + "list");
        args.add(MavenInvocation.PLUGIN + "build-classpath");
        args.add("-DincludeScope=" + context.scope().mavenIncludeScope());
        args.add("-DexcludeReactor=true");
        args.add("-DexcludeTransitive=false");
        args.add("-DoutputAbsoluteArtifactFilename=true");
        args.add("-DappendOutput=false");
        args.add("-Dsort=false");
        args.add("-DoutputFile=" + listOutput);
        args.add("-Dmdep.outputFile=" + classpathOutput);
        args.add("-Dmdep.pathSeparator=@@");
        args.add("-Dmdep.regenerateFile=true");
        return args;
    }

    public static boolean missingReactorArtifact(String output, Set<String> reactor) {
        if (output == null || reactor.isEmpty()) {
            return false;
        }
        if (!output.contains("Could not resolve dependencies") && !output.contains("Could not find artifact")) {
            return false;
        }
        Matcher matcher = MISSING_JAR.matcher(output);
        while (matcher.find()) {
            if (reactor.contains(matcher.group(1) + ":" + matcher.group(2))) {
                return true;
            }
        }
        return false;
    }

    public static void clearMissingReactorArtifacts(String output, Set<String> reactor, Path repository) {
        if (output == null || repository == null) {
            return;
        }
        Matcher matcher = MISSING_JAR.matcher(output);
        while (matcher.find()) {
            String identity = matcher.group(1) + ":" + matcher.group(2);
            if (!reactor.contains(identity)) {
                continue;
            }
            Path dir = repository.resolve(matcher.group(1).replace('.', '/')).resolve(matcher.group(2)).resolve(matcher.group(3));
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var children = Files.list(dir)) {
                boolean hasJar = children.anyMatch(path -> path.getFileName().toString().endsWith(".jar"));
                if (!hasJar) {
                    Fs.deleteQuietly(dir);
                }
            } catch (IOException ignored) {
            }
        }
    }

    static List<ResolvedArtifact> parseList(Path file, ClasspathType scope, Set<String> reactor) {
        if (!Files.isRegularFile(file)) {
            throw new JdepException("Maven 未写出依赖列表: " + file);
        }
        List<ResolvedArtifact> artifacts = new ArrayList<>();
        boolean resolved = false;
        try {
            for (String raw : Files.readAllLines(file)) {
                String line = ANSI.matcher(raw).replaceAll("").trim();
                if (line.startsWith("The following files have been resolved")) {
                    resolved = true;
                    continue;
                }
                if (line.startsWith("The following files were skipped")
                        || line.startsWith("The following files have NOT been resolved")) {
                    resolved = false;
                    continue;
                }
                if (!resolved || line.isBlank() || "none".equals(line)) {
                    continue;
                }
                ResolvedArtifact artifact = parseArtifact(strip(line), scope, reactor);
                if (artifact != null) {
                    artifacts.add(artifact);
                }
            }
        } catch (IOException ex) {
            throw new JdepException("读取依赖列表失败: " + file, ex);
        }
        return artifacts;
    }

    private static String strip(String line) {
        int optional = line.indexOf(" (optional)");
        if (optional >= 0) {
            line = line.substring(0, optional).trim();
        }
        int module = line.indexOf(" -- module ");
        if (module >= 0) {
            line = line.substring(0, module).trim();
        }
        return line;
    }

    static ResolvedArtifact parseArtifact(String line, ClasspathType scope, Set<String> reactor) {
        Matcher matcher = ARTIFACT_LINE.matcher(line);
        if (!matcher.matches()) {
            return null;
        }
        String artifactScope = matcher.group(2);
        if (!scopeIncluded(artifactScope, scope)) {
            return null;
        }
        String pathText = matcher.group(3);
        String[] parts = matcher.group(1).split(":", -1);
        if (parts.length != 4 && parts.length != 5) {
            return null;
        }
        String groupId = parts[0];
        String artifactId = parts[1];
        String type = parts[2];
        String classifier = parts.length == 5 ? parts[3] : "";
        String version = parts[parts.length - 1];
        if ("pom".equals(type)) {
            return null;
        }
        Path jar = Path.of(pathText);
        boolean isReactor = reactor.contains(groupId + ":" + artifactId);
        if (!Files.isRegularFile(jar)) {
            if (isReactor || pathText.contains("/target/") || pathText.contains("\\target\\")) {
                return new ResolvedArtifact(groupId, artifactId, version, classifier, type, artifactScope, jar, true);
            }
            return null;
        }
        return new ResolvedArtifact(groupId, artifactId, version, classifier, type, artifactScope, jar.toAbsolutePath().normalize(), isReactor);
    }

    static boolean scopeIncluded(String artifactScope, ClasspathType scope) {
        return switch (scope) {
            case COMPILE -> "compile".equals(artifactScope) || "provided".equals(artifactScope) || "system".equals(artifactScope);
            case RUNTIME -> "compile".equals(artifactScope) || "runtime".equals(artifactScope);
            case TEST -> !"import".equals(artifactScope);
        };
    }

    static List<Path> parseClasspath(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            String text = Files.readString(file).trim();
            if (text.isBlank()) {
                return List.of();
            }
            List<Path> paths = new ArrayList<>();
            for (String part : text.split(Pattern.quote("@@"))) {
                if (!part.isBlank()) {
                    paths.add(Path.of(part.trim()).toAbsolutePath().normalize());
                }
            }
            return paths;
        } catch (IOException ex) {
            return List.of();
        }
    }

    static List<ResolvedArtifact> order(List<ResolvedArtifact> listed, List<Path> classpath) {
        Map<Path, ResolvedArtifact> byPath = new LinkedHashMap<>();
        for (ResolvedArtifact artifact : listed) {
            if (artifact.jar() != null) {
                byPath.putIfAbsent(artifact.jar().toAbsolutePath().normalize(), artifact);
            }
        }
        if (classpath.isEmpty()) {
            return listed;
        }
        List<ResolvedArtifact> ordered = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (Path path : classpath) {
            ResolvedArtifact artifact = byPath.get(path);
            if (artifact != null && seen.add(artifact.jar().toAbsolutePath().normalize())) {
                ordered.add(artifact);
            }
        }
        for (ResolvedArtifact artifact : listed) {
            if (artifact.jar() == null || seen.add(artifact.jar().toAbsolutePath().normalize())) {
                ordered.add(artifact);
            }
        }
        return ordered;
    }
}

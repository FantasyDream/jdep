package io.jdep.view;

import io.jdep.JdepException;
import io.jdep.Log;
import io.jdep.config.JdepPaths;
import io.jdep.model.ClasspathType;
import io.jdep.model.ClasspathView;
import io.jdep.model.ResolvedModule;
import io.jdep.model.SourceArtifact;
import io.jdep.model.SourceType;
import io.jdep.model.ViewAlias;
import io.jdep.model.ViewArtifact;
import io.jdep.model.ViewConflict;
import io.jdep.model.ViewManifest;
import io.jdep.store.Fs;
import io.jdep.store.HashUtils;
import io.jdep.store.MetadataFiles;
import io.jdep.store.SourceStore;
import io.jdep.view.ClassFileInspector.ClassEntry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ClasspathViewBuilder {
    public static final int SCHEMA_VERSION = 1;

    private final JdepPaths paths;
    private final ClassFileInspector inspector;

    public ClasspathViewBuilder(JdepPaths paths, ClassFileInspector inspector) {
        this.paths = paths;
        this.inspector = inspector;
    }

    public ClasspathView build(ResolvedModule module, List<SourceArtifact> sources, ClasspathType scope, boolean force) {
        String hash = fingerprint(module, sources, scope);
        Path dest = paths.views().resolve(hash);
        Path manifestFile = dest.resolve(".jdep").resolve("manifest.json");
        if (!force && Files.isRegularFile(manifestFile)) {
            Log.info(module.artifactId() + " 复用视图 " + hash.substring(0, 12));
            return new ClasspathView(hash, dest, MetadataFiles.readManifest(manifestFile));
        }
        Path lock = paths.locks().resolve("view-" + hash + ".lock");
        return Fs.withLock(lock, () -> {
            if (!force && Files.isRegularFile(manifestFile)) {
                return new ClasspathView(hash, dest, MetadataFiles.readManifest(manifestFile));
            }
            Path staging = paths.views().resolve(hash + ".staging-" + UUID.randomUUID());
            try {
                ViewManifest manifest = buildStaging(staging, module, sources, scope, hash);
                publish(staging, dest, force);
                return new ClasspathView(hash, dest, manifest);
            } catch (Exception ex) {
                Fs.deleteRecursive(staging);
                if (ex instanceof JdepException jdep) {
                    throw jdep;
                }
                throw new JdepException("发布视图失败: " + ex.getMessage(), ex);
            }
        });
    }

    private ViewManifest buildStaging(Path staging, ResolvedModule module, List<SourceArtifact> sources,
                                      ClasspathType scope, String hash) {
        Map<String, Link> links = new LinkedHashMap<>();
        Map<String, List<String>> discarded = new LinkedHashMap<>();
        List<ViewAlias> aliases = new ArrayList<>();
        List<ViewArtifact> artifacts = new ArrayList<>();
        for (SourceArtifact source : sources) {
            artifacts.add(toViewArtifact(source));
            if (source.sourceRoot() == null || source.metadata().sourceType() == SourceType.UNAVAILABLE
                    || source.metadata().sourceType() == SourceType.REACTOR) {
                continue;
            }
            if (source.artifact().jar() == null || !Files.isRegularFile(source.artifact().jar())) {
                continue;
            }
            try {
                linkArtifact(source, module.javaVersion(), links, discarded, aliases);
            } catch (IOException ex) {
                throw new JdepException("构建视图失败: " + source.artifact().coordinate(), ex);
            }
        }
        for (Map.Entry<String, Link> entry : links.entrySet()) {
            createLink(staging, entry.getKey(), entry.getValue().target());
        }
        boolean partial = artifacts.stream().anyMatch(artifact ->
                "FAILED".equals(artifact.status()) || "PARTIAL".equals(artifact.status())
                        || "UNAVAILABLE".equals(artifact.sourceType()));
        ViewManifest manifest = new ViewManifest(SCHEMA_VERSION, hash, scope.name(), module.javaVersion(),
                partial ? "PARTIAL" : "COMPLETE", artifacts);
        Path meta = staging.resolve(".jdep");
        MetadataFiles.writeManifest(meta.resolve("manifest.json"), manifest);
        MetadataFiles.writeConflicts(meta.resolve("conflicts.json"), conflicts(discarded, links));
        MetadataFiles.writeAliases(meta.resolve("aliases.json"), aliases);
        Log.info(module.artifactId() + " 视图链接 " + links.size() + " 个源码文件");
        return manifest;
    }

    private void linkArtifact(SourceArtifact source, int javaVersion, Map<String, Link> links,
                              Map<String, List<String>> discarded, List<ViewAlias> aliases) throws IOException {
        String coordinate = source.artifact().coordinate();
        for (ClassEntry entry : inspector.inspect(source.artifact().jar(), javaVersion)) {
            Path target = source.sourceRoot().resolve(entry.sourceRelativePath());
            if (!Files.isRegularFile(target)) {
                continue;
            }
            target = target.toAbsolutePath().normalize();
            if (entry.moduleInfo()) {
                String rel = ".jdep/modules/" + SourceStore.safe(coordinate) + "/module-info.java";
                put(links, discarded, rel, target, coordinate, false);
                continue;
            }
            String actual = entry.sourceRelativePath();
            put(links, discarded, actual, target, coordinate, true);
            String conventional = conventional(entry.binaryName());
            if (!conventional.equals(actual)) {
                aliases.add(new ViewAlias(entry.binaryName(), actual));
                put(links, discarded, conventional, target, coordinate, false);
            }
        }
    }

    private static void put(Map<String, Link> links, Map<String, List<String>> discarded, String rel, Path target,
                            String coordinate, boolean recordConflict) {
        if (rel == null || rel.isBlank() || rel.contains("..")) {
            return;
        }
        Link existing = links.get(rel);
        if (existing == null) {
            links.put(rel, new Link(target, coordinate));
            return;
        }
        if (existing.target().equals(target)) {
            return;
        }
        if (recordConflict) {
            discarded.computeIfAbsent(rel, key -> new ArrayList<>()).add(coordinate);
        }
    }

    private static List<ViewConflict> conflicts(Map<String, List<String>> discarded, Map<String, Link> links) {
        List<ViewConflict> conflicts = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : discarded.entrySet()) {
            Link kept = links.get(entry.getKey());
            conflicts.add(new ViewConflict(entry.getKey(), kept == null ? "" : kept.coordinate(), entry.getValue()));
        }
        return conflicts;
    }

    private static void createLink(Path root, String relative, Path target) {
        Path link = root;
        for (String part : relative.split("/")) {
            if (part.isBlank() || ".".equals(part) || "..".equals(part)) {
                throw new JdepException("非法视图路径: " + relative);
            }
            link = link.resolve(part);
        }
        try {
            Files.createDirectories(link.getParent());
            if (Files.exists(link)) {
                return;
            }
            Files.createSymbolicLink(link, target);
        } catch (IOException ex) {
            throw new JdepException("创建符号链接失败: " + link + "（需要符号链接权限）", ex);
        }
    }

    private static void publish(Path staging, Path dest, boolean force) throws IOException {
        if (!Files.exists(dest)) {
            Files.move(staging, dest);
            return;
        }
        if (!force) {
            Fs.deleteRecursive(staging);
            return;
        }
        Path backup = dest.resolveSibling(dest.getFileName() + ".stale-" + UUID.randomUUID());
        Files.move(dest, backup);
        try {
            Files.move(staging, dest);
        } catch (IOException ex) {
            Files.move(backup, dest);
            throw ex;
        }
        Fs.deleteQuietly(backup);
    }

    static String fingerprint(ResolvedModule module, List<SourceArtifact> sources, ClasspathType scope) {
        StringBuilder sb = new StringBuilder();
        sb.append("schema=").append(SCHEMA_VERSION).append('\n');
        sb.append("type=").append(scope.name()).append('\n');
        sb.append("java=").append(module.javaVersion()).append('\n');
        sb.append("conflict=first-wins\n");
        sb.append("view=1\n");
        for (SourceArtifact source : sources) {
            sb.append(source.artifact().coordinate()).append('|')
                    .append(nullToEmpty(source.artifact().scope())).append('|')
                    .append(nullToEmpty(source.artifact().classifier())).append('|')
                    .append(nullToEmpty(source.metadata().binaryHash())).append('|')
                    .append(nullToEmpty(source.metadata().cacheKey())).append('|')
                    .append(source.metadata().sourceType().name()).append('|')
                    .append(source.metadata().status().name()).append('\n');
        }
        return HashUtils.sha256(sb.toString());
    }

    private static ViewArtifact toViewArtifact(SourceArtifact source) {
        return new ViewArtifact(
                source.artifact().coordinate(),
                source.metadata().sourceType().name(),
                source.metadata().binaryHash(),
                source.metadata().status().name(),
                source.metadata().cacheKey(),
                source.metadata().reason()
        );
    }

    static String conventional(String binaryName) {
        String outer = binaryName;
        int dollar = outer.indexOf('$');
        if (dollar >= 0) {
            outer = outer.substring(0, dollar);
        }
        int dot = outer.lastIndexOf('.');
        String simple = dot >= 0 ? outer.substring(dot + 1) : outer;
        String pkg = dot >= 0 ? outer.substring(0, dot).replace('.', '/') + "/" : "";
        return pkg + simple + ".java";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private record Link(Path target, String coordinate) {
    }
}

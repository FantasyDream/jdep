package io.jdep.ext;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.resolver.filter.ArtifactFilter;
import org.apache.maven.execution.BuildSummary;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

final class FastFingerprint {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    static final class ArtifactEntry {
        final String groupId;
        final String artifactId;
        final String version;
        final String classifier;
        final String type;
        final String scope;
        final String jar;
        final boolean reactor;

        ArtifactEntry(String groupId, String artifactId, String version, String classifier,
                      String type, String scope, String jar, boolean reactor) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.version = version;
            this.classifier = classifier;
            this.type = type;
            this.scope = scope;
            this.jar = jar;
            this.reactor = reactor;
        }
    }

    static final class DirtyModule {
        final String groupId;
        final String artifactId;
        final Path baseDir;
        final int javaVersion;
        final String scope;
        final String fastFingerprint;
        final String pomFingerprint;
        final List<ArtifactEntry> artifacts;

        DirtyModule(String groupId, String artifactId, Path baseDir, int javaVersion,
                    String scope, String fastFingerprint, String pomFingerprint, List<ArtifactEntry> artifacts) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.baseDir = baseDir;
            this.javaVersion = javaVersion;
            this.scope = scope;
            this.fastFingerprint = fastFingerprint;
            this.pomFingerprint = pomFingerprint;
            this.artifacts = artifacts;
        }
    }

    private FastFingerprint() {
    }

    static final class CapturedProject {
        final Set<Artifact> artifacts;
        final List<String> compileElements;
        final List<String> runtimeElements;
        final List<String> testElements;

        CapturedProject(Set<Artifact> artifacts, List<String> compileElements,
                        List<String> runtimeElements, List<String> testElements) {
            this.artifacts = artifacts;
            this.compileElements = compileElements;
            this.runtimeElements = runtimeElements;
            this.testElements = testElements;
        }
    }

    static List<DirtyModule> collectDirtyModules(MavenSession session, Path jdepHome,
                                                 ReactorScanner.ScanResult scan, String defaultScope) {
        return collectDirtyModules(session, jdepHome, scan, defaultScope, java.util.Collections.<Path, CapturedProject>emptyMap());
    }

    static List<DirtyModule> collectDirtyModules(MavenSession session, Path jdepHome,
                                                 ReactorScanner.ScanResult scan, String defaultScope,
                                                 Map<Path, CapturedProject> captured) {
        List<DirtyModule> dirty = new ArrayList<DirtyModule>();
        List<MavenProject> projects = session.getProjects();
        if (projects == null || projects.isEmpty()) {
            projects = session.getAllProjects();
        }
        if (projects == null) {
            return dirty;
        }
        for (MavenProject project : projects) {
            if ("pom".equalsIgnoreCase(project.getPackaging()) || project.getBasedir() == null) {
                continue;
            }
            Path baseDir = project.getBasedir().toPath().toAbsolutePath().normalize();
            CapturedProject cap = captured == null ? null : captured.get(baseDir);
            ensureArtifactsVisible(project);
            if (!dependenciesReady(session, project, cap)) {
                continue;
            }
            Map<String, Object> record = readProjectRecord(jdepHome, baseDir);
            String scope = resolveScope(record, defaultScope);
            int javaVersion = resolveJavaVersion(project);
            List<ArtifactEntry> entries = extractOrderedArtifacts(project, cap, scope, scan.reactorIdentities);
            String fp = computeFastFingerprint(scope, javaVersion, entries);
            if (!isCleanAndHealthy(jdepHome, baseDir, fp, record)) {
                dirty.add(new DirtyModule(
                        nonBlank(project.getGroupId(), "unknown"),
                        nonBlank(project.getArtifactId(), "unknown"),
                        baseDir,
                        javaVersion,
                        scope,
                        fp,
                        scan.pomFingerprint,
                        entries
                ));
            }
        }
        return dirty;
    }

    private static void ensureArtifactsVisible(MavenProject project) {
        Set<Artifact> current = project.getArtifacts();
        if (current == null || current.isEmpty()) {
            project.setArtifactFilter(new ArtifactFilter() {
                @Override
                public boolean include(Artifact artifact) {
                    return artifact != null;
                }
            });
        }
    }

    private static boolean dependenciesReady(MavenSession session, MavenProject project, CapturedProject cap) {
        Set<Artifact> effective = effectiveArtifacts(project, cap);
        if (session.getResult() != null && session.getResult().hasExceptions()) {
            BuildSummary summary = session.getResult().getBuildSummary(project);
            List<Throwable> exceptions = session.getResult().getExceptions();
            if (exceptions != null) {
                for (Throwable t : exceptions) {
                    if (isResolutionFailure(t) && (effective == null || effective.isEmpty())) {
                        return false;
                    }
                }
            }
            if (summary == null && (effective == null || effective.isEmpty())
                    && (project.getDependencies() != null && !project.getDependencies().isEmpty())) {
                return false;
            }
        }
        return effective != null;
    }

    private static boolean isResolutionFailure(Throwable throwable) {
        Throwable cur = throwable;
        int depth = 0;
        while (cur != null && depth++ < 10) {
            String name = cur.getClass().getName();
            if (name.contains("DependencyResolution")
                    || name.contains("ArtifactResolution")
                    || name.contains("ProjectBuilding")
                    || name.contains("ModelBuilding")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String resolveScope(Map<String, Object> record, String defaultScope) {
        String existing = MiniJson.str(record, "scope");
        if (existing != null) {
            String upper = existing.trim().toUpperCase(Locale.ROOT);
            if ("COMPILE".equals(upper) || "RUNTIME".equals(upper) || "TEST".equals(upper)) {
                return upper;
            }
        }
        if (defaultScope != null) {
            String upper = defaultScope.trim().toUpperCase(Locale.ROOT);
            if ("COMPILE".equals(upper) || "RUNTIME".equals(upper) || "TEST".equals(upper)) {
                return upper;
            }
        }
        return "COMPILE";
    }

    private static Set<Artifact> effectiveArtifacts(MavenProject project, CapturedProject cap) {
        Set<Artifact> direct = project.getArtifacts();
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }
        return cap != null && cap.artifacts != null ? cap.artifacts : direct;
    }

    private static List<ArtifactEntry> extractOrderedArtifacts(MavenProject project, CapturedProject cap,
                                                             String scope, Set<String> reactor) {
        Set<Artifact> rawArtifacts = effectiveArtifacts(project, cap);
        if (rawArtifacts == null || rawArtifacts.isEmpty()) {
            return new ArrayList<ArtifactEntry>();
        }
        Map<Path, Artifact> byPath = new LinkedHashMap<Path, Artifact>();
        List<Artifact> candidates = new ArrayList<Artifact>();
        for (Artifact artifact : rawArtifacts) {
            if ("pom".equalsIgnoreCase(artifact.getType())) {
                continue;
            }
            String artifactScope = artifact.getScope() == null ? "compile" : artifact.getScope();
            if (!scopeIncluded(artifactScope, scope)) {
                continue;
            }
            candidates.add(artifact);
            File file = artifact.getFile();
            if (file != null) {
                byPath.put(file.toPath().toAbsolutePath().normalize(), artifact);
            }
        }
        List<String> classpath = classpathElements(project, cap, scope);
        List<ArtifactEntry> ordered = new ArrayList<ArtifactEntry>(candidates.size());
        Set<Artifact> added = new LinkedHashSet<Artifact>();
        for (String elem : classpath) {
            if (elem == null || elem.trim().isEmpty()) {
                continue;
            }
            Path p = Paths.get(elem).toAbsolutePath().normalize();
            Artifact matched = byPath.get(p);
            if (matched != null && added.add(matched)) {
                ordered.add(toEntry(matched, reactor));
            }
        }
        for (Artifact artifact : candidates) {
            if (added.add(artifact)) {
                ordered.add(toEntry(artifact, reactor));
            }
        }
        return ordered;
    }

    private static ArtifactEntry toEntry(Artifact artifact, Set<String> reactor) {
        String groupId = nonBlank(artifact.getGroupId(), "unknown");
        String artifactId = nonBlank(artifact.getArtifactId(), "unknown");
        String version = nonBlank(artifact.getVersion(), artifact.getBaseVersion() == null ? "unknown" : artifact.getBaseVersion());
        String classifier = artifact.getClassifier() == null ? "" : artifact.getClassifier();
        String type = artifact.getType() == null ? "jar" : artifact.getType();
        String scope = artifact.getScope() == null ? "compile" : artifact.getScope();
        String jarPath = artifact.getFile() == null ? "" : artifact.getFile().toPath().toAbsolutePath().normalize().toString();
        boolean isReactor = reactor.contains(groupId + ":" + artifactId)
                || jarPath.contains("/target/")
                || jarPath.contains("\\target\\");
        return new ArtifactEntry(groupId, artifactId, version, classifier, type, scope, jarPath, isReactor);
    }

    private static List<String> classpathElements(MavenProject project, CapturedProject cap, String scope) {
        Set<Artifact> direct = project.getArtifacts();
        if (direct == null || direct.isEmpty()) {
            if (cap != null) {
                if ("RUNTIME".equals(scope) && cap.runtimeElements != null) {
                    return cap.runtimeElements;
                }
                if ("TEST".equals(scope) && cap.testElements != null) {
                    return cap.testElements;
                }
                if (cap.compileElements != null) {
                    return cap.compileElements;
                }
            }
        }
        try {
            if ("RUNTIME".equals(scope)) {
                return project.getRuntimeClasspathElements();
            }
            if ("TEST".equals(scope)) {
                return project.getTestClasspathElements();
            }
            return project.getCompileClasspathElements();
        } catch (Exception ex) {
            return new ArrayList<String>();
        }
    }

    private static boolean scopeIncluded(String artifactScope, String scope) {
        if ("COMPILE".equals(scope)) {
            return "compile".equals(artifactScope) || "provided".equals(artifactScope) || "system".equals(artifactScope);
        }
        if ("RUNTIME".equals(scope)) {
            return "compile".equals(artifactScope) || "runtime".equals(artifactScope);
        }
        return !"import".equals(artifactScope);
    }

    private static int resolveJavaVersion(MavenProject project) {
        Properties props = project.getProperties();
        if (props != null) {
            String[] keys = {"maven.compiler.release", "maven.compiler.source", "java.version", "maven.compiler.target"};
            for (String key : keys) {
                int parsed = parseJava(props.getProperty(key));
                if (parsed > 0) {
                    return parsed;
                }
            }
        }
        int runtime = parseJava(System.getProperty("java.specification.version"));
        return runtime > 0 ? runtime : 8;
    }

    private static int parseJava(String raw) {
        if (raw == null || raw.trim().isEmpty() || raw.contains("${")) {
            return -1;
        }
        String value = raw.trim();
        if (value.startsWith("1.")) {
            value = value.substring(2);
        }
        int dot = value.indexOf('.');
        if (dot > 0) {
            value = value.substring(0, dot);
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static String computeFastFingerprint(String scope, int javaVersion, List<ArtifactEntry> entries) {
        StringBuilder sb = new StringBuilder();
        sb.append(scope).append('|').append(javaVersion).append('\n');
        for (ArtifactEntry entry : entries) {
            long size = -1L;
            long mtime = -1L;
            if (!entry.reactor && entry.jar != null && !entry.jar.isEmpty()) {
                File f = new File(entry.jar);
                if (f.isFile()) {
                    size = f.length();
                    mtime = f.lastModified();
                }
            }
            sb.append(entry.groupId).append(':')
                    .append(entry.artifactId).append(':')
                    .append(entry.version).append(':')
                    .append(entry.classifier).append(':')
                    .append(entry.scope).append(':')
                    .append(entry.reactor ? "REACTOR" : entry.jar).append(':')
                    .append(size).append(':')
                    .append(mtime).append('\n');
        }
        return "sha256:" + MiniJson.sha256(sb.toString());
    }

    private static boolean isCleanAndHealthy(Path jdepHome, Path moduleDir, String fp, Map<String, Object> record) {
        String recordedFp = MiniJson.str(record, "fastFingerprint");
        if (recordedFp == null || !recordedFp.equals(fp)) {
            return false;
        }
        Path link = moduleDir.resolve(".dependency");
        if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            if (!isLinkOrJunction(link)) {
                return false;
            }
            Path target = resolveTarget(link);
            if (target == null) {
                return false;
            }
            Path viewsDir = jdepHome.resolve("views").toAbsolutePath().normalize();
            if (!target.startsWith(viewsDir)) {
                return false;
            }
            return Files.isDirectory(target) && Files.isRegularFile(target.resolve(".jdep").resolve("manifest.json"));
        } catch (Exception ex) {
            return false;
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
        } catch (Exception ex) {
            return false;
        }
    }

    private static Path resolveTarget(Path link) throws Exception {
        if (Files.isSymbolicLink(link)) {
            Path target = Files.readSymbolicLink(link);
            Path abs = target.isAbsolute() ? target : link.getParent().resolve(target);
            return abs.normalize();
        }
        return link.toRealPath();
    }

    private static Map<String, Object> readProjectRecord(Path jdepHome, Path moduleDir) {
        String key = MiniJson.sha256(moduleDir.toAbsolutePath().normalize().toString()).substring(0, 16);
        Path recordFile = jdepHome.resolve("projects").resolve(key).resolve("project.json");
        if (!Files.isRegularFile(recordFile)) {
            return java.util.Collections.emptyMap();
        }
        try {
            return MiniJson.parseObject(new String(Files.readAllBytes(recordFile), StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return java.util.Collections.emptyMap();
        }
    }

    private static String nonBlank(String s, String fallback) {
        return s == null || s.trim().isEmpty() ? fallback : s;
    }
}

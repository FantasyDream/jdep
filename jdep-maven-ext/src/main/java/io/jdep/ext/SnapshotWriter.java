package io.jdep.ext;

import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class SnapshotWriter {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private SnapshotWriter() {
    }

    static void dispatch(MavenSession session, Path jdepHome, Path projectRoot,
                         List<FastFingerprint.DirtyModule> dirtyModules, Map<String, Object> config,
                         Map<String, Object> setup) {
        String jdepBin = resolveJdepBin(setup);
        if (jdepBin == null) {
            return;
        }
        try {
            Files.createDirectories(jdepHome.resolve("tmp"));
            Files.createDirectories(jdepHome.resolve("logs"));
            Path snapshot = jdepHome.resolve("tmp").resolve("resolved-" + UUID.randomUUID() + ".json");
            String json = buildSnapshotJson(session, projectRoot, dirtyModules);
            Files.write(snapshot, json.getBytes(StandardCharsets.UTF_8));

            String projectHash = MiniJson.sha256(projectRoot.toAbsolutePath().normalize().toString()).substring(0, 16);
            Path logFile = jdepHome.resolve("logs").resolve("auto-sync-" + projectHash + ".log");

            List<String> cmd = new ArrayList<String>();
            cmd.add(jdepBin);
            cmd.add("sync");
            cmd.add("--from-resolved");
            cmd.add(snapshot.toString());
            cmd.add("--auto");

            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(projectRoot.toFile());
            builder.environment().put("JDEP_HOOK_ACTIVE", "1");
            String envHome = System.getenv("JDEP_HOME");
            if (envHome != null && !envHome.trim().isEmpty()) {
                builder.environment().put("JDEP_HOME", envHome);
            }
            String javaHome = resolveJavaHome();
            if (javaHome != null) {
                builder.environment().put("JAVA_HOME", javaHome);
            }
            File nullDev = new File(WINDOWS ? "NUL" : "/dev/null");
            if (nullDev.exists()) {
                builder.redirectInput(ProcessBuilder.Redirect.from(nullDev));
            }
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            builder.start();

            Map<String, Object> autoSync = MiniJson.obj(config, "autoSync");
            if (MiniJson.bool(autoSync, "notifyStderr", true)) {
                System.err.println("[jdep] 检测到 " + dirtyModules.size() + " 个模块依赖变更，已在后台更新 .dependency");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String resolveJdepBin(Map<String, Object> setup) {
        String bin = MiniJson.str(setup, "jdepBin");
        if (bin != null && !bin.trim().isEmpty()) {
            Path p = Paths.get(bin);
            if (Files.isExecutable(p)) {
                return p.toAbsolutePath().normalize().toString();
            }
        }
        return null;
    }

    private static String buildSnapshotJson(MavenSession session, Path projectRoot,
                                            List<FastFingerprint.DirtyModule> dirtyModules) {
        MavenExecutionRequest req = session.getRequest();
        boolean offline = session.isOffline() || (req != null && req.isOffline());
        String javaHome = resolveJavaHome();
        String mavenExec = resolveMavenExecutable(projectRoot);
        String localRepo = resolveLocalRepo(session, req);
        String userSettings = req != null && req.getUserSettingsFile() != null && req.getUserSettingsFile().isFile()
                ? req.getUserSettingsFile().getAbsolutePath() : null;
        String globalSettings = req != null && req.getGlobalSettingsFile() != null && req.getGlobalSettingsFile().isFile()
                ? req.getGlobalSettingsFile().getAbsolutePath() : null;
        List<String> profiles = req != null && req.getActiveProfiles() != null ? req.getActiveProfiles() : new ArrayList<String>();

        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\n");
        sb.append("  \"schemaVersion\": 1,\n");
        sb.append("  \"generatedAt\": ").append(MiniJson.quote(Instant.now().toString())).append(",\n");
        sb.append("  \"trigger\": \"maven-hook\",\n");
        sb.append("  \"projectRoot\": ").append(MiniJson.quote(projectRoot.toString())).append(",\n");
        sb.append("  \"offline\": ").append(offline).append(",\n");
        sb.append("  \"javaHome\": ").append(MiniJson.quote(javaHome)).append(",\n");
        sb.append("  \"mavenExecutable\": ").append(MiniJson.quote(mavenExec)).append(",\n");
        sb.append("  \"localRepository\": ").append(MiniJson.quote(localRepo)).append(",\n");
        sb.append("  \"userSettingsFile\": ").append(MiniJson.quote(userSettings)).append(",\n");
        sb.append("  \"globalSettingsFile\": ").append(MiniJson.quote(globalSettings)).append(",\n");
        sb.append("  \"activeProfiles\": [");
        for (int i = 0; i < profiles.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(MiniJson.quote(profiles.get(i)));
        }
        sb.append("],\n");
        sb.append("  \"modules\": [\n");
        for (int i = 0; i < dirtyModules.size(); i++) {
            FastFingerprint.DirtyModule m = dirtyModules.get(i);
            sb.append("    {\n");
            sb.append("      \"groupId\": ").append(MiniJson.quote(m.groupId)).append(",\n");
            sb.append("      \"artifactId\": ").append(MiniJson.quote(m.artifactId)).append(",\n");
            sb.append("      \"baseDir\": ").append(MiniJson.quote(m.baseDir.toString())).append(",\n");
            sb.append("      \"javaVersion\": ").append(m.javaVersion).append(",\n");
            sb.append("      \"scope\": ").append(MiniJson.quote(m.scope)).append(",\n");
            sb.append("      \"fastFingerprint\": ").append(MiniJson.quote(m.fastFingerprint)).append(",\n");
            sb.append("      \"pomFingerprint\": ").append(MiniJson.quote(m.pomFingerprint)).append(",\n");
            sb.append("      \"artifacts\": [");
            for (int j = 0; j < m.artifacts.size(); j++) {
                FastFingerprint.ArtifactEntry a = m.artifacts.get(j);
                sb.append(j == 0 ? "\n" : ",\n");
                sb.append("        {");
                sb.append("\"groupId\": ").append(MiniJson.quote(a.groupId)).append(", ");
                sb.append("\"artifactId\": ").append(MiniJson.quote(a.artifactId)).append(", ");
                sb.append("\"version\": ").append(MiniJson.quote(a.version)).append(", ");
                sb.append("\"classifier\": ").append(MiniJson.quote(a.classifier)).append(", ");
                sb.append("\"type\": ").append(MiniJson.quote(a.type)).append(", ");
                sb.append("\"scope\": ").append(MiniJson.quote(a.scope)).append(", ");
                sb.append("\"jar\": ").append(MiniJson.quote(a.jar)).append(", ");
                sb.append("\"reactor\": ").append(a.reactor);
                sb.append("}");
            }
            sb.append(m.artifacts.isEmpty() ? "]\n" : "\n      ]\n");
            sb.append("    }").append(i + 1 < dirtyModules.size() ? "," : "").append('\n');
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String resolveJavaHome() {
        String env = System.getenv("JAVA_HOME");
        if (env != null && !env.trim().isEmpty() && Files.isDirectory(Paths.get(env))) {
            return Paths.get(env).toAbsolutePath().normalize().toString();
        }
        String prop = System.getProperty("java.home");
        if (prop == null || prop.trim().isEmpty()) {
            return null;
        }
        Path p = Paths.get(prop).toAbsolutePath().normalize();
        if ("jre".equals(p.getFileName() != null ? p.getFileName().toString() : "") && p.getParent() != null) {
            Path parent = p.getParent();
            if (Files.isRegularFile(parent.resolve("bin").resolve(WINDOWS ? "javac.exe" : "javac"))
                    || Files.isRegularFile(parent.resolve("bin").resolve(WINDOWS ? "java.exe" : "java"))) {
                return parent.toString();
            }
        }
        return p.toString();
    }

    private static String resolveMavenExecutable(Path projectRoot) {
        Path dir = projectRoot;
        while (dir != null) {
            Path wrapper = dir.resolve(WINDOWS ? "mvnw.cmd" : "mvnw");
            if (Files.isRegularFile(wrapper)) {
                return wrapper.toAbsolutePath().normalize().toString();
            }
            dir = dir.getParent();
        }
        String mavenHome = System.getProperty("maven.home");
        if (mavenHome != null && !mavenHome.trim().isEmpty()) {
            Path bin = Paths.get(mavenHome, "bin", WINDOWS ? "mvn.cmd" : "mvn");
            if (Files.isRegularFile(bin)) {
                return bin.toAbsolutePath().normalize().toString();
            }
        }
        return null;
    }

    private static String resolveLocalRepo(MavenSession session, MavenExecutionRequest req) {
        if (session.getLocalRepository() != null && session.getLocalRepository().getBasedir() != null) {
            return Paths.get(session.getLocalRepository().getBasedir()).toAbsolutePath().normalize().toString();
        }
        if (req != null && req.getLocalRepositoryPath() != null) {
            return req.getLocalRepositoryPath().toPath().toAbsolutePath().normalize().toString();
        }
        return Paths.get(MiniJson.userHome(), ".m2", "repository").toString();
    }
}

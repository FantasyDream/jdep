package io.jdep.ext;

import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

final class TriggerGuard {
    private static final List<String> CI_ENVS = Arrays.asList(
            "CI", "JENKINS_URL", "HUDSON_URL", "GITHUB_ACTIONS", "GITLAB_CI",
            "BUILD_ID", "TEAMCITY_VERSION", "BITBUCKET_BUILD_NUMBER", "AZURE_PIPELINES",
            "CODEBUILD_BUILD_ID", "TF_BUILD", "CIRCLECI", "TRAVIS"
    );

    private static final Set<String> ALLOW_GOALS = new HashSet<String>(Arrays.asList(
            "compile", "test-compile", "test", "package", "verify", "install",
            "process-classes", "process-test-classes", "prepare-package",
            "dependency:resolve", "spring-boot:run", "quarkus:dev"
    ));

    private TriggerGuard() {
    }

    static boolean shouldTrigger(MavenSession session, Path jdepHome, Path projectRoot, Map<String, Object> config) {
        if ("1".equals(System.getenv("JDEP_HOOK_ACTIVE")) || "0".equals(System.getenv("JDEP_AUTO_SYNC"))) {
            return false;
        }
        if (isSkipProperty(session)) {
            return false;
        }
        Map<String, Object> autoSync = MiniJson.obj(config, "autoSync");
        if (!MiniJson.bool(autoSync, "enabled", true)) {
            return false;
        }
        for (String env : CI_ENVS) {
            String value = System.getenv(env);
            if (value != null && !value.trim().isEmpty()) {
                return false;
            }
        }
        MavenExecutionRequest request = session.getRequest();
        List<String> goals = request == null ? null : request.getGoals();
        if (goals == null || goals.isEmpty()) {
            return false;
        }
        boolean allowed = false;
        for (String raw : goals) {
            if (raw == null) {
                continue;
            }
            String goal = raw.trim().toLowerCase(Locale.ROOT);
            if (isBlacklisted(goal)) {
                return false;
            }
            if (ALLOW_GOALS.contains(goal)) {
                allowed = true;
            }
        }
        if (!allowed) {
            return false;
        }
        if (isExcludedPath(projectRoot, jdepHome, MiniJson.strList(autoSync, "excludePaths"))) {
            return false;
        }
        return true;
    }

    private static boolean isSkipProperty(MavenSession session) {
        if ("true".equalsIgnoreCase(System.getProperty("jdep.skip"))) {
            return true;
        }
        Properties userProps = session.getUserProperties();
        if (userProps != null && "true".equalsIgnoreCase(userProps.getProperty("jdep.skip"))) {
            return true;
        }
        Properties sysProps = session.getSystemProperties();
        return sysProps != null && "true".equalsIgnoreCase(sysProps.getProperty("jdep.skip"));
    }

    private static boolean isBlacklisted(String goal) {
        return "deploy".equals(goal)
                || goal.endsWith(":deploy")
                || goal.startsWith("release:")
                || goal.contains(":release:")
                || "site".equals(goal)
                || goal.startsWith("site:")
                || goal.contains(":site:")
                || goal.startsWith("gpg:")
                || goal.contains(":gpg:")
                || goal.startsWith("nexus-staging:")
                || goal.contains(":nexus-staging:");
    }

    private static boolean isExcludedPath(Path projectRoot, Path jdepHome, List<String> customExcludes) {
        if (projectRoot == null) {
            return true;
        }
        Path realRoot = real(projectRoot);
        Path m2 = real(Paths.get(MiniJson.userHome(), ".m2"));
        if (realRoot.startsWith(m2) || realRoot.startsWith(real(jdepHome))) {
            return true;
        }
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null && !tmp.trim().isEmpty()) {
            Path tmpReal = real(Paths.get(tmp));
            if (realRoot.startsWith(tmpReal)) {
                return true;
            }
        }
        for (String raw : customExcludes) {
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            Path excluded = real(Paths.get(raw.trim()));
            if (realRoot.startsWith(excluded)) {
                return true;
            }
        }
        return false;
    }

    static Path real(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException ex) {
            return normalized;
        }
    }
}

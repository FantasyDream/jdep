package io.jdep.ext;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;

import javax.inject.Named;
import javax.inject.Singleton;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Named("jdep")
@Singleton
public final class JdepEventSpy extends AbstractEventSpy {
    private final Map<MavenSession, Map<Path, FastFingerprint.CapturedProject>> capturedBySession =
            new ConcurrentHashMap<MavenSession, Map<Path, FastFingerprint.CapturedProject>>();

    @Override
    public void onEvent(Object event) {
        try {
            if (!(event instanceof ExecutionEvent)) {
                return;
            }
            ExecutionEvent exec = (ExecutionEvent) event;
            MavenSession session = exec.getSession();
            if (session == null) {
                return;
            }
            ExecutionEvent.Type type = exec.getType();
            if (type == ExecutionEvent.Type.MojoSucceeded || type == ExecutionEvent.Type.ProjectSucceeded) {
                captureProject(session, exec.getProject());
                return;
            }
            if (type != ExecutionEvent.Type.SessionEnded) {
                return;
            }
            Map<Path, FastFingerprint.CapturedProject> captured = capturedBySession.remove(session);
            handleSessionEnded(session, captured);
        } catch (Throwable ignored) {
        }
    }

    private void captureProject(MavenSession session, MavenProject project) {
        if (project == null || project.getBasedir() == null || "pom".equalsIgnoreCase(project.getPackaging())) {
            return;
        }
        Set<Artifact> artifacts = project.getArtifacts();
        if (artifacts == null || artifacts.isEmpty()) {
            return;
        }
        Path baseDir = project.getBasedir().toPath().toAbsolutePath().normalize();
        Map<Path, FastFingerprint.CapturedProject> byDir = capturedBySession.get(session);
        if (byDir == null) {
            Map<Path, FastFingerprint.CapturedProject> created = new ConcurrentHashMap<Path, FastFingerprint.CapturedProject>();
            Map<Path, FastFingerprint.CapturedProject> prev = capturedBySession.putIfAbsent(session, created);
            byDir = prev != null ? prev : created;
        }
        FastFingerprint.CapturedProject existing = byDir.get(baseDir);
        if (existing != null && existing.artifacts.size() > artifacts.size()) {
            return;
        }
        Set<Artifact> copy = new LinkedHashSet<Artifact>(artifacts);
        List<String> compile = safeElements(project, "COMPILE");
        List<String> runtime = safeElements(project, "RUNTIME");
        List<String> test = safeElements(project, "TEST");
        byDir.put(baseDir, new FastFingerprint.CapturedProject(copy, compile, runtime, test));
    }

    private static List<String> safeElements(MavenProject project, String scope) {
        try {
            if ("RUNTIME".equals(scope)) {
                return new ArrayList<String>(project.getRuntimeClasspathElements());
            }
            if ("TEST".equals(scope)) {
                return new ArrayList<String>(project.getTestClasspathElements());
            }
            return new ArrayList<String>(project.getCompileClasspathElements());
        } catch (Exception ex) {
            return Collections.emptyList();
        }
    }

    private static void handleSessionEnded(MavenSession session, Map<Path, FastFingerprint.CapturedProject> captured) {
        Path jdepHome = resolveJdepHome();
        Map<String, Object> config = readJson(jdepHome.resolve("config.json"));
        Map<String, Object> setup = readJson(jdepHome.resolve("setup.json"));

        Path fallbackRoot = resolveFallbackRoot(session);
        ReactorScanner.ScanResult scan = ReactorScanner.scan(session, fallbackRoot);
        Path projectRoot = scan.root;
        if (projectRoot == null || !TriggerGuard.shouldTrigger(session, jdepHome, projectRoot, config)) {
            return;
        }

        Map<String, Object> autoSync = MiniJson.obj(config, "autoSync");
        String defaultScope = MiniJson.str(autoSync, "defaultScope");
        List<FastFingerprint.DirtyModule> dirty = FastFingerprint.collectDirtyModules(
                session, jdepHome, scan, defaultScope, captured);
        if (dirty.isEmpty()) {
            return;
        }
        SnapshotWriter.dispatch(session, jdepHome, projectRoot, dirty, config, setup);
    }

    private static Path resolveJdepHome() {
        String env = System.getenv("JDEP_HOME");
        if (env != null && !env.trim().isEmpty()) {
            return Paths.get(env).toAbsolutePath().normalize();
        }
        return Paths.get(MiniJson.userHome(), ".jdep").toAbsolutePath().normalize();
    }

    private static Path resolveFallbackRoot(MavenSession session) {
        if (session.getTopLevelProject() != null && session.getTopLevelProject().getBasedir() != null) {
            return session.getTopLevelProject().getBasedir().toPath().toAbsolutePath().normalize();
        }
        String execRoot = session.getExecutionRootDirectory();
        if (execRoot != null && !execRoot.trim().isEmpty()) {
            return Paths.get(execRoot).toAbsolutePath().normalize();
        }
        return Paths.get("").toAbsolutePath().normalize();
    }

    private static Map<String, Object> readJson(Path file) {
        if (!Files.isRegularFile(file)) {
            return Collections.emptyMap();
        }
        try {
            return MiniJson.parseObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return Collections.emptyMap();
        }
    }
}

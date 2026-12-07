package io.jdep.resolver.maven;

import io.jdep.JdepException;
import io.jdep.config.JdepPaths;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class MavenExecutor {
    public static final String MVN_ARGS_HINT = "可用 -mvn 附带 Maven 参数，例如: jdep sync -mvn \"-Pprofile -Dkey=value -U\"";
    private static final Pattern SECRET = Pattern.compile(
            "(?i)([\\w.-]*(?:password|passwd|passphrase|secret|token|api[._-]?key|authorization)[\\w.-]*\\s*[=:]\\s*)"
                    + "(?:Bearer\\s+\\S+|\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;]+)");
    private static final Pattern URL = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s<>\\\"']+");

    public record MavenResult(int exitCode, String output) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    public MavenResult run(Path workingDirectory, List<String> arguments, Duration timeout) {
        return run(workingDirectory, arguments, timeout, null, null);
    }

    public MavenResult run(Path workingDirectory, List<String> arguments, Duration timeout, String javaHome, String mavenExecutable) {
        List<String> command = new ArrayList<>(commandPrefix(workingDirectory, mavenExecutable));
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workingDirectory.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("JDEP_HOOK_ACTIVE", "1");
        if (javaHome != null && !javaHome.isBlank()) {
            Path home = Path.of(javaHome).toAbsolutePath().normalize();
            if (Files.isDirectory(home)) {
                builder.environment().put("JAVA_HOME", home.toString());
                String currentPath = builder.environment().getOrDefault("PATH", "");
                String sep = java.io.File.pathSeparator;
                builder.environment().put("PATH", home.resolve("bin") + (currentPath.isEmpty() ? "" : sep + currentPath));
            }
        }
        try {
            Process process = builder.start();
            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> read(process, output), "jdep-maven");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                reader.join(1000);
                throw new JdepException("Maven 执行超时\n" + tail(output.toString()));
            }
            reader.join(2000);
            return new MavenResult(process.exitValue(), output.toString());
        } catch (IOException ex) {
            throw new JdepException("无法执行 Maven: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new JdepException("Maven 执行被中断", ex);
        }
    }

    public static String scrub(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String masked = SECRET.matcher(text).replaceAll("$1***");
        masked = URL.matcher(masked).replaceAll("<url>");
        String home = JdepPaths.userHome();
        return home == null || home.length() <= 1 ? masked : masked.replace(home, "~");
    }

    public static String tail(String text) {
        String scrubbed = scrub(text);
        String[] lines = scrubbed.split("\n", -1);
        int from = Math.max(0, lines.length - 80);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString().trim();
    }

    private static void read(Process process, StringBuilder output) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (output) {
                    output.append(line).append('\n');
                    if (output.length() > 2_000_000) {
                        output.delete(0, output.length() - 1_000_000);
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    static List<String> commandPrefix(Path projectDir, String mavenExecutable) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (mavenExecutable != null && !mavenExecutable.isBlank()) {
            Path explicit = Path.of(mavenExecutable);
            if (Files.isRegularFile(explicit)) {
                if (!windows && !Files.isExecutable(explicit) && explicit.getFileName().toString().equals("mvnw")) {
                    return List.of("sh", explicit.toString());
                }
                return List.of(explicit.toString());
            }
        }
        Path dir = projectDir.toAbsolutePath().normalize();
        while (dir != null) {
            if (windows) {
                Path wrapper = dir.resolve("mvnw.cmd");
                if (Files.isRegularFile(wrapper)) {
                    return List.of(wrapper.toString());
                }
            }
            Path wrapper = dir.resolve("mvnw");
            if (Files.isRegularFile(wrapper)) {
                if (!windows && !Files.isExecutable(wrapper)) {
                    return List.of("sh", wrapper.toString());
                }
                return List.of(wrapper.toString());
            }
            dir = dir.getParent();
        }
        return List.of(windows ? "mvn.cmd" : "mvn");
    }
}

package io.jdep.setup;

import io.jdep.JdepException;
import io.jdep.config.JdepPaths;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class GlobalGitIgnoreInstaller {
    private static final String BEGIN = "# >>> jdep >>>";
    private static final String END = "# <<< jdep <<<";
    private static final String ENTRY = ".dependency";

    private GlobalGitIgnoreInstaller() {
    }

    public static Path resolveExcludesFile() {
        String configured = runGit("config", "--global", "--path", "--get", "core.excludesFile");
        if (configured != null && !configured.isBlank()) {
            return expandTilde(configured.trim());
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isBlank()) {
            return Path.of(xdg, "git", "ignore").toAbsolutePath().normalize();
        }
        return Path.of(JdepPaths.userHome(), ".config", "git", "ignore").toAbsolutePath().normalize();
    }

    public static Path install() {
        Path file = resolveExcludesFile();
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            List<String> lines = Files.isRegularFile(file)
                    ? Files.readAllLines(file, StandardCharsets.UTF_8)
                    : List.of();
            if (hasDependencyRule(lines)) {
                return file;
            }
            List<String> out = new ArrayList<>(lines);
            if (!out.isEmpty() && !out.get(out.size() - 1).isBlank()) {
                out.add("");
            }
            out.add(BEGIN);
            out.add(ENTRY);
            out.add(END);
            Files.writeString(file, String.join(System.lineSeparator(), out) + System.lineSeparator(), StandardCharsets.UTF_8);
            return file;
        } catch (IOException ex) {
            throw new JdepException("写入全局 Git 忽略文件失败: " + file, ex);
        }
    }

    public static boolean uninstall(Path recordedFile) {
        Path file = recordedFile != null ? recordedFile : resolveExcludesFile();
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            boolean skipping = false;
            boolean changed = false;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.equals(BEGIN)) {
                    skipping = true;
                    changed = true;
                    continue;
                }
                if (skipping) {
                    if (trimmed.equals(END)) {
                        skipping = false;
                    }
                    continue;
                }
                out.add(line);
            }
            if (!changed) {
                return false;
            }
            while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) {
                out.remove(out.size() - 1);
            }
            if (out.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Files.writeString(file, String.join(System.lineSeparator(), out) + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            return true;
        } catch (IOException ex) {
            throw new JdepException("清理全局 Git 忽略文件失败: " + file, ex);
        }
    }

    public static boolean isInstalled() {
        Path file = resolveExcludesFile();
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            return hasDependencyRule(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            return false;
        }
    }

    private static boolean hasDependencyRule(List<String> lines) {
        for (String line : lines) {
            String trimmed = line.trim();
            if (".dependency".equals(trimmed) || "/.dependency".equals(trimmed) || "**/.dependency".equals(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static Path expandTilde(String raw) {
        if (raw.startsWith("~/") || raw.startsWith("~\\")) {
            return Path.of(JdepPaths.userHome(), raw.substring(2)).toAbsolutePath().normalize();
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }

    static String runGit(String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        for (String arg : args) {
            cmd.add(arg);
        }
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (out.length() > 0) out.append('\n');
                    out.append(line);
                }
            }
            if (!p.waitFor(5, TimeUnit.SECONDS) || p.exitValue() != 0) {
                return null;
            }
            return out.toString();
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }
}

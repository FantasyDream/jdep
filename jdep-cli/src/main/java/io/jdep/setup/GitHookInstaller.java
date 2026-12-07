package io.jdep.setup;

import io.jdep.JdepException;
import io.jdep.Log;
import io.jdep.config.JdepPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

public final class GitHookInstaller {
    private static final String BEGIN = "# >>> jdep >>>";
    private static final String END = "# <<< jdep <<<";

    private GitHookInstaller() {
    }

    public static Path install(Path jdepBin) {
        String common = GlobalGitIgnoreInstaller.runGit("rev-parse", "--path-format=absolute", "--git-common-dir");
        if (common == null) {
            Log.warn("当前目录不在 Git 仓库中，已跳过 Git Hook 配置。");
            return null;
        }
        String custom = GlobalGitIgnoreInstaller.runGit("config", "--get", "core.hooksPath");
        if (custom != null) {
            Log.warn("当前仓库使用自定义 core.hooksPath，已跳过 Git Hook 配置。");
            return null;
        }
        Path hooks = Path.of(common).resolve("hooks");
        boolean installed = tryInstall(hooks.resolve("post-checkout"), jdepBin, true);
        installed |= tryInstall(hooks.resolve("post-merge"), jdepBin, false);
        return installed ? hooks : null;
    }

    private static boolean tryInstall(Path file, Path jdepBin, boolean postCheckout) {
        try {
            if (Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(file) || !Files.isRegularFile(file)
                        || !Files.readAllLines(file, StandardCharsets.UTF_8).contains(BEGIN))) {
                Log.warn("已保留现有 Git Hook: " + file);
                return false;
            }
            writeHook(file, jdepBin, postCheckout);
            return true;
        } catch (IOException | JdepException ex) {
            Log.warn("无法安装 Git Hook: " + file);
            return false;
        }
    }

    public static boolean uninstall(Path hooksDir) {
        boolean removed = removeBlock(hooksDir.resolve("post-checkout"));
        return removeBlock(hooksDir.resolve("post-merge")) || removed;
    }

    public static boolean uninstallLegacy(JdepPaths paths) {
        Path hooks = paths.gitHooksDir();
        String current = GlobalGitIgnoreInstaller.runGit("config", "--global", "--get", "core.hooksPath");
        if (current != null && expandTilde(current).equals(hooks)
                && GlobalGitIgnoreInstaller.runGit("config", "--global", "--unset", "core.hooksPath") == null) {
            Log.warn("无法撤销旧版全局 Git Hook 配置。");
            return false;
        }
        boolean removed = uninstall(hooks);
        return removed || current != null && expandTilde(current).equals(hooks);
    }

    public static boolean isInstalled(Path hooksDir) {
        return isManagedHook(hooksDir.resolve("post-checkout"))
                || isManagedHook(hooksDir.resolve("post-merge"));
    }

    private static boolean isManagedHook(Path file) {
        try {
            return !Files.isSymbolicLink(file) && Files.isRegularFile(file)
                    && Files.readAllLines(file, StandardCharsets.UTF_8).contains(BEGIN);
        } catch (IOException ex) {
            return false;
        }
    }

    private static void writeHook(Path file, Path jdepBin, boolean postCheckout) {
        String bin = "'" + jdepBin.toAbsolutePath().normalize().toString().replace("'", "'\\''") + "'";
        List<String> block = List.of(
                BEGIN,
                postCheckout
                        ? "if [ \"${3:-1}\" = \"1\" ] && [ -f \"pom.xml\" ] && git diff --name-only \"$1\" \"$2\" 2>/dev/null | grep -qE '(^|/)pom\\.xml$|^\\.mvn/maven\\.config$'; then"
                        : "if [ -f \"pom.xml\" ] && git diff --name-only ORIG_HEAD HEAD 2>/dev/null | grep -qE '(^|/)pom\\.xml$|^\\.mvn/maven\\.config$'; then",
                "  if [ -x " + bin + " ]; then",
                "    nohup " + bin + " sync --if-changed --auto >/dev/null 2>&1 &",
                "  fi",
                "fi",
                END
        );
        try {
            Files.createDirectories(file.getParent());
            List<String> existing = Files.isRegularFile(file)
                    ? Files.readAllLines(file, StandardCharsets.UTF_8)
                    : List.of("#!/bin/sh");
            List<String> out = new ArrayList<>();
            boolean skipping = false;
            for (String line : existing) {
                if (line.trim().equals(BEGIN)) {
                    skipping = true;
                    continue;
                }
                if (skipping) {
                    if (line.trim().equals(END)) {
                        skipping = false;
                    }
                    continue;
                }
                out.add(line);
            }
            if (out.isEmpty()) {
                out.add("#!/bin/sh");
            }
            out.addAll(block);
            Files.writeString(file, String.join(System.lineSeparator(), out) + System.lineSeparator(), StandardCharsets.UTF_8);
            makeExecutable(file);
        } catch (IOException ex) {
            throw new JdepException("写入 Git Hook 失败: " + file, ex);
        }
    }

    private static boolean removeBlock(Path file) {
        if (!isManagedHook(file)) {
            return false;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            boolean skipping = false;
            boolean changed = false;
            for (String line : lines) {
                if (line.trim().equals(BEGIN)) {
                    skipping = true;
                    changed = true;
                    continue;
                }
                if (skipping) {
                    if (line.trim().equals(END)) {
                        skipping = false;
                    }
                    continue;
                }
                out.add(line);
            }
            if (!changed) {
                return false;
            }
            boolean onlyShebang = out.stream().allMatch(s -> s.isBlank() || s.trim().startsWith("#!"));
            if (onlyShebang) {
                Files.deleteIfExists(file);
            } else {
                Files.writeString(file, String.join(System.lineSeparator(), out) + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    private static void makeExecutable(Path file) {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return;
        }
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE
            );
            Files.setPosixFilePermissions(file, perms);
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }

    private static Path expandTilde(String raw) {
        if (raw.startsWith("~/") || raw.startsWith("~\\")) {
            return Path.of(JdepPaths.userHome(), raw.substring(2)).toAbsolutePath().normalize();
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }
}

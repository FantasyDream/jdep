package io.jdep.setup;

import io.jdep.JdepException;
import io.jdep.config.JdepConfig;
import io.jdep.config.JdepPaths;
import io.jdep.store.Fs;
import io.jdep.store.MetadataFiles;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class SetupManager {
    private static final String EMBEDDED_EXT = "/META-INF/jdep/jdep-maven-ext.jar";

    private SetupManager() {
    }

    public record SetupResult(
            Path jdepBin,
            Path extJar,
            String extSha256,
            Path mavenRcFile,
            Path globalIgnoreFile,
            List<Path> libExtTargets,
            boolean gitHookInstalled
    ) {
    }

    public record DoctorReport(
            boolean ok,
            List<CheckItem> items,
            Path extJar
    ) {
    }

    public record CheckItem(String name, boolean ok, String detail) {
    }

    public static SetupResult setup(boolean installLibExt, Path explicitMavenHome,
                                    boolean noGitIgnore, boolean installGitHook) {
        JdepPaths paths = JdepPaths.resolve();
        Optional<MetadataFiles.SetupRecord> previous = readSetupQuietly(paths.setupFile());
        Path libExtTarget = installLibExt ? resolveLibExtTarget(explicitMavenHome) : null;

        paths.ensure();
        JdepConfig.load(paths);
        Path jdepBin = resolveSelfExecutable();
        Path extJar = extractExtensionJar(paths.extJar());
        String sha256 = sha256File(extJar);
        Path rcFile = MavenRcInstaller.defaultRcFile();
        MavenRcInstaller.install(rcFile, extJar);

        Path globalIgnore = noGitIgnore ? null : GlobalGitIgnoreInstaller.install();
        Set<String> libExtTargets = new LinkedHashSet<>(
                previous.map(MetadataFiles.SetupRecord::libExtTargets).orElse(List.of()));
        List<Path> installedLibExt = List.of();
        if (libExtTarget != null) {
            try {
                Files.copy(extJar, libExtTarget, StandardCopyOption.REPLACE_EXISTING);
                libExtTargets.add(libExtTarget.toString());
                installedLibExt = List.of(libExtTarget);
            } catch (IOException ex) {
                throw new JdepException("复制到 Maven lib/ext 失败（可能需要写权限）: " + libExtTarget, ex);
            }
        }

        GitHookInstaller.uninstallLegacy(paths);
        Path installedHookDirectory = installGitHook ? GitHookInstaller.install(jdepBin) : null;
        Set<String> hookDirectories = new LinkedHashSet<>(
                previous.map(MetadataFiles.SetupRecord::gitHookDirectories).orElse(List.of()));
        if (installedHookDirectory != null) {
            hookDirectories.add(installedHookDirectory.toString());
        }

        String ignoreFile = globalIgnore == null
                ? previous.map(MetadataFiles.SetupRecord::globalIgnoreFile).orElse(null)
                : globalIgnore.toString();
        MetadataFiles.SetupRecord record = new MetadataFiles.SetupRecord(
                jdepBin.toString(), paths.home().toString(), extJar.toString(), sha256, rcFile.toString(),
                ignoreFile, List.copyOf(libExtTargets), !hookDirectories.isEmpty(),
                List.copyOf(hookDirectories), Instant.now().toString()
        );
        MetadataFiles.writeSetup(paths.setupFile(), record);
        return new SetupResult(jdepBin, extJar, sha256, rcFile, globalIgnore, installedLibExt,
                installedHookDirectory != null);
    }

    private static Path resolveLibExtTarget(Path explicitMavenHome) {
        Path mavenHome = resolveMavenHome(explicitMavenHome);
        if (mavenHome == null) {
            throw new JdepException("未检测到 Maven 安装目录，请通过 --maven-home 指定");
        }
        Path libExtDir = mavenHome.resolve("lib").resolve("ext");
        if (!Files.isDirectory(libExtDir) || !Files.isWritable(libExtDir)) {
            throw new JdepException("Maven lib/ext 目录不存在或不可写: " + libExtDir);
        }
        return libExtDir.resolve("jdep-maven-ext.jar");
    }

    public static DoctorReport doctor() {
        JdepPaths paths = JdepPaths.resolve();
        List<CheckItem> items = new ArrayList<>();
        Optional<MetadataFiles.SetupRecord> recOpt = readSetupQuietly(paths.setupFile());

        Path jdepBin = recOpt.map(MetadataFiles.SetupRecord::jdepBin)
                .map(Path::of)
                .orElseGet(SetupManager::resolveSelfExecutable);
        boolean binOk = Files.isRegularFile(jdepBin) && Files.isExecutable(jdepBin);
        items.add(new CheckItem("jdep 可执行文件", binOk, jdepBin.toString()));

        Path extJar = paths.extJar();
        boolean extExists = Files.isRegularFile(extJar);
        items.add(new CheckItem("Maven 扩展 JAR", extExists, extJar.toString()));

        Path rcFile = recOpt.map(MetadataFiles.SetupRecord::mavenRcFile)
                .filter(s -> s != null && !s.isBlank())
                .map(Path::of)
                .orElseGet(MavenRcInstaller::defaultRcFile);
        boolean rcOk = MavenRcInstaller.isInstalled(rcFile, extJar);
        items.add(new CheckItem("~/.mavenrc 注入", rcOk, rcFile.toString()));

        boolean ignoreOk = GlobalGitIgnoreInstaller.isInstalled();
        Path ignoreFile = GlobalGitIgnoreInstaller.resolveExcludesFile();
        items.add(new CheckItem("全局 Git 忽略", ignoreOk, ignoreFile.toString()));

        if (recOpt.isPresent()) {
            MetadataFiles.SetupRecord rec = recOpt.get();
            for (String libExt : rec.libExtTargets()) {
                Path target = Path.of(libExt);
                items.add(new CheckItem("Maven lib/ext", Files.isRegularFile(target), target.toString()));
            }
            for (String gitHooks : rec.gitHookDirectories()) {
                Path dir = Path.of(gitHooks);
                items.add(new CheckItem("仓库 Git Hook", GitHookInstaller.isInstalled(dir), gitHooks));
            }
            if (rec.gitHookInstalled() && rec.gitHookDirectories().isEmpty()) {
                items.add(new CheckItem("旧版全局 Git Hook", GitHookInstaller.isInstalled(paths.gitHooksDir()),
                        paths.gitHooksDir().toString()));
            }
        }

        boolean allOk = items.stream().allMatch(CheckItem::ok);
        return new DoctorReport(allOk, items, extJar);
    }

    public static List<String> teardown(boolean keepCache) {
        JdepPaths paths = JdepPaths.resolve();
        List<String> actions = new ArrayList<>();
        Optional<MetadataFiles.SetupRecord> recOpt = readSetupQuietly(paths.setupFile());

        Path rcFile = recOpt.map(MetadataFiles.SetupRecord::mavenRcFile)
                .filter(s -> s != null && !s.isBlank())
                .map(Path::of)
                .orElseGet(MavenRcInstaller::defaultRcFile);
        if (MavenRcInstaller.uninstall(rcFile)) {
            actions.add("已移除 Maven 启动配置中的 JDep 块: " + rcFile);
        }

        Path ignoreFile = recOpt.map(MetadataFiles.SetupRecord::globalIgnoreFile)
                .filter(s -> s != null && !s.isBlank())
                .map(Path::of)
                .orElse(null);
        if (GlobalGitIgnoreInstaller.uninstall(ignoreFile)) {
            actions.add("已移除全局 Git 忽略中的 .dependency 规则");
        }

        if (GitHookInstaller.uninstallLegacy(paths)) {
            actions.add("已移除旧版全局 Git Hook 配置");
        }

        if (recOpt.isPresent()) {
            for (String gitHooks : recOpt.get().gitHookDirectories()) {
                if (GitHookInstaller.uninstall(Path.of(gitHooks))) {
                    actions.add("已移除仓库 Git Hook: " + gitHooks);
                }
            }
            for (String libExt : recOpt.get().libExtTargets()) {
                Path target = Path.of(libExt);
                if (Fs.deleteQuietly(target)) {
                    actions.add("已删除 Maven lib/ext 扩展: " + target);
                }
            }
        }

        if (Fs.deleteQuietly(paths.extDir())) {
            actions.add("已删除扩展目录: " + paths.extDir());
        }
        Fs.deleteQuietly(paths.setupFile());

        if (!keepCache) {
            Fs.deleteRecursive(paths.repository());
            Fs.deleteRecursive(paths.views());
            Fs.deleteRecursive(paths.projects());
            Fs.deleteRecursive(paths.tmp());
            Fs.deleteRecursive(paths.locks());
            Fs.deleteRecursive(paths.logs());
            actions.add("已清理 JDep 缓存与日志: " + paths.home());
        } else {
            actions.add("已保留缓存目录: " + paths.home());
        }
        return actions;
    }

    public static Path extractExtensionJar(Path target) {
        try (InputStream in = SetupManager.class.getResourceAsStream(EMBEDDED_EXT)) {
            if (in == null) {
                throw new JdepException("当前 jdep 未内嵌 jdep-maven-ext.jar，请用完整包重新编译");
            }
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (IOException ex) {
            throw new JdepException("释放 Maven 扩展失败: " + target, ex);
        }
    }

    public static Path resolveSelfExecutable() {
        Optional<String> cmd = ProcessHandle.current().info().command();
        if (cmd.isPresent() && !cmd.get().isBlank()) {
            Path p = Path.of(cmd.get()).toAbsolutePath().normalize();
            String name = p.getFileName().toString().toLowerCase();
            if (!name.startsWith("java")) {
                return p;
            }
        }
        try {
            var source = SetupManager.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                Path codePath = Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
                if (Files.isRegularFile(codePath)) {
                    Path sibling = codePath.getParent().resolve("jdep");
                    if (Files.isExecutable(sibling)) {
                        return sibling;
                    }
                    Path parentTarget = codePath.getParent().getParent();
                    if (parentTarget != null) {
                        Path rootBin = parentTarget.resolve("target").resolve("jdep");
                        if (Files.isExecutable(rootBin)) {
                            return rootBin;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return Path.of("jdep");
    }

    private static Path resolveMavenHome(Path explicit) {
        if (explicit != null) {
            return explicit.toAbsolutePath().normalize();
        }
        for (String env : List.of("MAVEN_HOME", "M2_HOME")) {
            String value = System.getenv(env);
            if (value != null && !value.isBlank()) {
                Path p = Path.of(value).toAbsolutePath().normalize();
                if (Files.isDirectory(p.resolve("lib").resolve("ext"))) {
                    return p;
                }
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            String exe = windows ? "mvn.cmd" : "mvn";
            Set<String> dirs = new LinkedHashSet<>(List.of(pathEnv.split(java.io.File.pathSeparator)));
            for (String dir : dirs) {
                if (dir.isBlank()) continue;
                Path bin = Path.of(dir, exe);
                if (Files.isRegularFile(bin)) {
                    try {
                        Path real = bin.toRealPath();
                        Path home = real.getParent() != null ? real.getParent().getParent() : null;
                        if (home != null && Files.isDirectory(home.resolve("lib").resolve("ext"))) {
                            return home;
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static Optional<MetadataFiles.SetupRecord> readSetupQuietly(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(MetadataFiles.readSetup(file));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static String sha256File(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = Files.readAllBytes(file);
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (IOException | NoSuchAlgorithmException ex) {
            return "";
        }
    }
}

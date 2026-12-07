package io.jdep.resolver.maven;

import io.jdep.JdepException;
import io.jdep.config.JdepPaths;
import io.jdep.model.ProjectContext;
import io.jdep.resolver.Xmls;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class MavenInvocation {
    public static final String PLUGIN = "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:";

    private MavenInvocation() {
    }

    public static List<String> splitShellArgs(String raw) {
        List<String> tokens = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        boolean hasToken = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                hasToken = true;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                hasToken = true;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                hasToken = true;
                continue;
            }
            if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }
            current.append(c);
            hasToken = true;
        }
        if (escaped) {
            current.append('\\');
            hasToken = true;
        }
        if (inSingle || inDouble) {
            throw new JdepException("Maven 参数引号未闭合: " + raw);
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    public static List<String> readMavenConfig(Path root) {
        if (root == null) {
            return List.of();
        }
        Path config = root.resolve(".mvn").resolve("maven.config");
        if (!Files.isRegularFile(config)) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(config)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                args.addAll(splitShellArgs(trimmed));
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return args;
    }

    public static boolean effectiveOffline(ProjectContext context) {
        return context.offline() || hasFlag(context.mavenArgs(), "-o", "--offline");
    }

    public static boolean hasExplicitUpdateSnapshots(List<String> cliArgs) {
        return hasFlag(cliArgs, "-U", "--update-snapshots");
    }

    public static boolean hasComplexSelection(List<String> cliArgs) {
        return hasOption(cliArgs, "-pl", "--projects")
                || hasFlag(cliArgs, "-am", "--also-make")
                || hasFlag(cliArgs, "-amd", "--also-make-dependents");
    }

    public static List<String> effectiveProfiles(ProjectContext context) {
        return effectiveProfiles(context, null);
    }

    public static List<String> effectiveProfiles(ProjectContext context, Path root) {
        Set<String> profiles = new LinkedHashSet<>(context.profiles());
        List<String> combined = new ArrayList<>(readMavenConfig(root));
        combined.addAll(context.mavenArgs());
        for (String value : extractOptionValues(combined, "-P", "--activate-profiles")) {
            for (String item : value.split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    profiles.add(trimmed);
                }
            }
        }
        return new ArrayList<>(profiles);
    }

    public static Map<String, String> effectiveProperties(ProjectContext context, Path root) {
        Map<String, String> props = new LinkedHashMap<>();
        List<String> combined = new ArrayList<>(readMavenConfig(root));
        combined.addAll(context.mavenArgs());
        for (String arg : combined) {
            if (arg == null || !arg.startsWith("-D")) {
                continue;
            }
            String body = arg.substring(2);
            int eq = body.indexOf('=');
            if (eq > 0) {
                props.put(body.substring(0, eq).trim(), body.substring(eq + 1));
            } else if (!body.isBlank()) {
                props.put(body.trim(), "true");
            }
        }
        return props;
    }

    public static Path effectiveStart(Path projectDir, List<String> mavenArgs) {
        List<String> files = extractOptionValues(mavenArgs, "-f", "--file");
        if (files.isEmpty()) {
            return projectDir;
        }
        Path candidate = Path.of(files.get(0));
        if (!candidate.isAbsolute()) {
            candidate = projectDir.resolve(candidate);
        }
        candidate = candidate.toAbsolutePath().normalize();
        return Files.isRegularFile(candidate) ? candidate.getParent() : candidate;
    }

    public static Path localRepository(List<String> mavenArgs, Path root) {
        List<String> combined = new ArrayList<>(readMavenConfig(root));
        combined.addAll(mavenArgs);
        String fromCli = findRepoLocalArg(mavenArgs);
        if (fromCli != null) {
            return Path.of(fromCli).toAbsolutePath().normalize();
        }
        String fromConfig = findRepoLocalArg(readMavenConfig(root));
        if (fromConfig != null) {
            return Path.of(fromConfig).toAbsolutePath().normalize();
        }
        String mavenOpts = System.getenv("MAVEN_OPTS");
        if (mavenOpts != null && !mavenOpts.isBlank()) {
            try {
                String fromOpts = findRepoLocalArg(splitShellArgs(mavenOpts));
                if (fromOpts != null) {
                    return Path.of(fromOpts).toAbsolutePath().normalize();
                }
            } catch (RuntimeException ignored) {
            }
        }
        List<String> userSettingsArgs = extractOptionValues(combined, "-s", "--settings");
        Path userSettings = userSettingsArgs.isEmpty()
                ? Path.of(JdepPaths.userHome(), ".m2", "settings.xml")
                : resolvePath(root, userSettingsArgs.get(0));
        Path fromUser = readLocalRepositoryFromSettings(userSettings);
        if (fromUser != null) {
            return fromUser;
        }
        List<String> globalSettingsArgs = extractOptionValues(combined, "-gs", "--global-settings");
        Path globalSettings = globalSettingsArgs.isEmpty()
                ? findMavenHomeSettings()
                : resolvePath(root, globalSettingsArgs.get(0));
        Path fromGlobal = readLocalRepositoryFromSettings(globalSettings);
        if (fromGlobal != null) {
            return fromGlobal;
        }
        return Path.of(JdepPaths.userHome(), ".m2", "repository");
    }

    public static List<String> sanitizeForPersistence(List<String> mavenArgs) {
        if (mavenArgs == null || mavenArgs.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < mavenArgs.size(); i++) {
            String arg = mavenArgs.get(i);
            if (arg == null || arg.isBlank()) {
                continue;
            }
            if ("-P".equals(arg) || "--activate-profiles".equals(arg)
                    || "-f".equals(arg) || "--file".equals(arg)
                    || "-s".equals(arg) || "--settings".equals(arg)
                    || "-gs".equals(arg) || "--global-settings".equals(arg)
                    || "-pl".equals(arg) || "--projects".equals(arg)) {
                out.add(arg);
                if (i + 1 < mavenArgs.size()) {
                    out.add(mavenArgs.get(++i));
                }
                continue;
            }
            if (arg.startsWith("-P") || arg.startsWith("--activate-profiles=")
                    || arg.startsWith("-f=") || arg.startsWith("--file=")
                    || arg.startsWith("-s=") || arg.startsWith("--settings=")
                    || arg.startsWith("-Dmaven.repo.local=")
                    || "-o".equals(arg) || "--offline".equals(arg)
                    || "-am".equals(arg) || "--also-make".equals(arg)) {
                out.add(arg);
            }
        }
        return out;
    }

    public static List<String> buildArgs(Path root, List<Path> moduleDirs, ProjectContext context,
                                         boolean packageFirst) {
        List<String> userArgs = context.mavenArgs().stream()
                .filter(arg -> arg != null && !arg.isBlank())
                .toList();
        List<String> args = new ArrayList<>();
        args.add("-B");
        args.addAll(stripProfiles(userArgs));
        if (!hasOption(userArgs, "-f", "--file")) {
            args.add("-f");
            args.add(root.resolve("pom.xml").toString());
        }
        if (context.offline() && !hasFlag(userArgs, "-o", "--offline")) {
            args.add("-o");
        }
        if (packageFirst && !hasSkipTests(userArgs)) {
            args.add("-DskipTests");
        }
        List<String> profiles = context.profiles().isEmpty() && !hasOption(userArgs, "-P", "--activate-profiles")
                ? List.of()
                : combineCliProfiles(context);
        if (!profiles.isEmpty()) {
            args.add("-P");
            args.add(String.join(",", profiles));
        }
        if (!hasOption(userArgs, "-pl", "--projects")) {
            List<String> selected = new ArrayList<>();
            for (Path moduleDir : moduleDirs) {
                String relative = root.relativize(moduleDir.toAbsolutePath().normalize()).toString().replace('\\', '/');
                if (!relative.isBlank() && !".".equals(relative)) {
                    selected.add(relative);
                }
            }
            if (!selected.isEmpty()) {
                args.add("-pl");
                args.add(String.join(",", selected));
                args.add("-am");
            }
        }
        if (packageFirst) {
            args.add("package");
        }
        return args;
    }

    private static List<String> combineCliProfiles(ProjectContext context) {
        Set<String> profiles = new LinkedHashSet<>(context.profiles());
        for (String value : extractOptionValues(context.mavenArgs(), "-P", "--activate-profiles")) {
            for (String item : value.split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    profiles.add(trimmed);
                }
            }
        }
        return new ArrayList<>(profiles);
    }

    private static String findRepoLocalArg(List<String> args) {
        for (String arg : args) {
            if (arg != null && arg.startsWith("-Dmaven.repo.local=")) {
                String value = arg.substring("-Dmaven.repo.local=".length()).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    private static Path resolvePath(Path root, String value) {
        Path p = Path.of(value);
        if (!p.isAbsolute() && root != null) {
            p = root.resolve(p);
        }
        return p.toAbsolutePath().normalize();
    }

    private static Path findMavenHomeSettings() {
        String mavenHome = System.getenv("MAVEN_HOME");
        if (mavenHome == null || mavenHome.isBlank()) {
            mavenHome = System.getenv("M2_HOME");
        }
        if (mavenHome != null && !mavenHome.isBlank()) {
            Path candidate = Path.of(mavenHome, "conf", "settings.xml");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            String exeName = windows ? "mvn.cmd" : "mvn";
            for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
                if (dir.isBlank()) continue;
                Path bin = Path.of(dir, exeName);
                if (Files.isRegularFile(bin)) {
                    try {
                        Path real = bin.toRealPath();
                        Path home = real.getParent() != null ? real.getParent().getParent() : null;
                        if (home != null) {
                            Path conf = home.resolve("conf").resolve("settings.xml");
                            if (Files.isRegularFile(conf)) {
                                return conf;
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static List<String> stripProfiles(List<String> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ("-P".equals(arg) || "--activate-profiles".equals(arg)) {
                i++;
                continue;
            }
            if (arg.startsWith("-P") && arg.length() > 2) {
                continue;
            }
            if (arg.startsWith("--activate-profiles=")) {
                continue;
            }
            out.add(arg);
        }
        return out;
    }

    private static List<String> extractOptionValues(List<String> args, String shortName, String longName) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals(shortName) || arg.equals(longName)) {
                if (i + 1 < args.size()) {
                    values.add(args.get(++i));
                }
            } else if (arg.startsWith(shortName + "=")) {
                values.add(arg.substring(shortName.length() + 1));
            } else if (arg.startsWith(longName + "=")) {
                values.add(arg.substring(longName.length() + 1));
            } else if (shortName.length() == 2 && arg.startsWith(shortName) && arg.length() > 2 && !arg.startsWith("--")) {
                values.add(arg.substring(2));
            }
        }
        return values;
    }

    private static boolean hasOption(List<String> args, String shortName, String longName) {
        for (String arg : args) {
            if (arg.equals(shortName) || arg.startsWith(shortName + "=")
                    || arg.equals(longName) || arg.startsWith(longName + "=")) {
                return true;
            }
            if (shortName.length() == 2 && arg.startsWith(shortName) && arg.length() > 2 && !arg.startsWith("--")) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasFlag(List<String> args, String shortName, String longName) {
        if (args == null) {
            return false;
        }
        for (String arg : args) {
            if (arg.equals(shortName) || arg.equals(longName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSkipTests(List<String> args) {
        for (String arg : args) {
            if ("-DskipTests".equals(arg) || arg.startsWith("-DskipTests=") || "-Dmaven.test.skip=true".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static Path readLocalRepositoryFromSettings(Path settingsFile) {
        if (settingsFile == null || !Files.isRegularFile(settingsFile)) {
            return null;
        }
        try {
            Document doc = Xmls.parse(settingsFile);
            Element root = doc.getDocumentElement();
            String value = Xmls.text(root, "localRepository");
            if (value == null || value.isBlank()) {
                return null;
            }
            String resolved = value.trim().replace("${user.home}", JdepPaths.userHome());
            if (resolved.contains("${")) {
                return null;
            }
            return Path.of(resolved).toAbsolutePath().normalize();
        } catch (RuntimeException ex) {
            return null;
        }
    }
}

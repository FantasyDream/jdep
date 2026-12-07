package io.jdep.config;

import java.nio.file.Path;

public final class JdepPaths {
    private final Path home;

    public JdepPaths(Path home) {
        this.home = home.toAbsolutePath().normalize();
    }

    public static String userHome() {
        String env = System.getenv("HOME");
        if (env != null && !env.isBlank() && !System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return env;
        }
        return System.getProperty("user.home");
    }

    public static JdepPaths resolve() {
        String env = System.getenv("JDEP_HOME");
        if (env != null && !env.isBlank()) {
            return new JdepPaths(Path.of(env));
        }
        return new JdepPaths(Path.of(userHome(), ".jdep"));
    }

    public Path home() {
        return home;
    }

    public Path repository() {
        return home.resolve("repository");
    }

    public Path views() {
        return home.resolve("views");
    }

    public Path projects() {
        return home.resolve("projects");
    }

    public Path locks() {
        return home.resolve("locks");
    }

    public Path tmp() {
        return home.resolve("tmp");
    }

    public Path logs() {
        return home.resolve("logs");
    }

    public Path extDir() {
        return home.resolve("ext");
    }

    public Path extJar() {
        return extDir().resolve("jdep-maven-ext.jar");
    }

    public Path gitHooksDir() {
        return home.resolve("git-hooks");
    }

    public Path setupFile() {
        return home.resolve("setup.json");
    }

    public Path configFile() {
        return home.resolve("config.json");
    }

    public void ensure() {
        try {
            java.nio.file.Files.createDirectories(repository());
            java.nio.file.Files.createDirectories(views());
            java.nio.file.Files.createDirectories(projects());
            java.nio.file.Files.createDirectories(locks());
            java.nio.file.Files.createDirectories(tmp());
            java.nio.file.Files.createDirectories(logs());
            java.nio.file.Files.createDirectories(extDir());
        } catch (java.io.IOException ex) {
            throw new io.jdep.JdepException("无法创建中央仓库目录: " + home, ex);
        }
    }
}

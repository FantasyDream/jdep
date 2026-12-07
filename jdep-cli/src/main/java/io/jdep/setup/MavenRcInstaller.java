package io.jdep.setup;

import io.jdep.JdepException;

import io.jdep.config.JdepPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class MavenRcInstaller {
    private static final String BEGIN_UNIX = "# >>> jdep >>>";
    private static final String END_UNIX = "# <<< jdep <<<";
    private static final String BEGIN_WIN = "rem >>> jdep >>>";
    private static final String END_WIN = "rem <<< jdep <<<";

    private MavenRcInstaller() {
    }

    public static Path defaultRcFile() {
        Path home = Path.of(JdepPaths.userHome()).toAbsolutePath().normalize();
        return isWindows() ? home.resolve("mavenrc_pre.bat") : home.resolve(".mavenrc");
    }

    public static void install(Path rcFile, Path extJar) {
        Path jar = extJar.toAbsolutePath().normalize();
        List<String> block = isWindows() ? windowsBlock(jar) : unixBlock(jar);
        String begin = isWindows() ? BEGIN_WIN : BEGIN_UNIX;
        String end = isWindows() ? END_WIN : END_UNIX;
        writeManagedBlock(rcFile, begin, end, block);
    }

    public static boolean uninstall(Path rcFile) {
        if (rcFile == null || !Files.isRegularFile(rcFile)) {
            return false;
        }
        String begin = isWindows() ? BEGIN_WIN : BEGIN_UNIX;
        String end = isWindows() ? END_WIN : END_UNIX;
        return removeManagedBlock(rcFile, begin, end);
    }

    public static boolean isInstalled(Path rcFile, Path extJar) {
        if (rcFile == null || !Files.isRegularFile(rcFile)) {
            return false;
        }
        try {
            String content = Files.readString(rcFile, StandardCharsets.UTF_8);
            String begin = isWindows() ? BEGIN_WIN : BEGIN_UNIX;
            return content.contains(begin) && content.contains(extJar.toAbsolutePath().normalize().toString());
        } catch (IOException ex) {
            return false;
        }
    }

    private static List<String> unixBlock(Path jar) {
        String p = jar.toString().replace("\"", "\\\"");
        return List.of(
                BEGIN_UNIX,
                "if [ -f \"" + p + "\" ]; then",
                "  case \" ${MAVEN_OPTS:-} \" in",
                "    *\"jdep-maven-ext.jar\"*) ;;",
                "    *\"-Dmaven.ext.class.path=\"*)",
                "      _jdep_ext=\"" + p + "\"",
                "      _jdep_prefix=\"${MAVEN_OPTS%%-Dmaven.ext.class.path=*}\"",
                "      _jdep_rest=\"${MAVEN_OPTS#*-Dmaven.ext.class.path=}\"",
                "      _jdep_val=\"${_jdep_rest%% *}\"",
                "      _jdep_suffix=\"${_jdep_rest#\"$_jdep_val\"}\"",
                "      export MAVEN_OPTS=\"${_jdep_prefix}-Dmaven.ext.class.path=${_jdep_val}:${_jdep_ext}${_jdep_suffix}\"",
                "      unset _jdep_ext _jdep_prefix _jdep_rest _jdep_val _jdep_suffix",
                "      ;;",
                "    *)",
                "      export MAVEN_OPTS=\"${MAVEN_OPTS:+$MAVEN_OPTS }-Dmaven.ext.class.path=" + p + "\"",
                "      ;;",
                "  esac",
                "fi",
                END_UNIX
        );
    }

    private static List<String> windowsBlock(Path jar) {
        String p = jar.toString();
        return List.of(
                BEGIN_WIN,
                "if exist \"" + p + "\" (",
                "  echo %MAVEN_OPTS% | findstr /C:\"jdep-maven-ext.jar\" >nul || set \"MAVEN_OPTS=%MAVEN_OPTS% -Dmaven.ext.class.path=" + p + "\"",
                ")",
                END_WIN
        );
    }

    private static void writeManagedBlock(Path file, String begin, String end, List<String> block) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            List<String> existing = Files.isRegularFile(file)
                    ? Files.readAllLines(file, StandardCharsets.UTF_8)
                    : List.of();
            List<String> cleaned = stripBlock(existing, begin, end);
            List<String> out = new ArrayList<>(cleaned);
            if (!out.isEmpty() && !out.get(out.size() - 1).isBlank()) {
                out.add("");
            }
            out.addAll(block);
            String text = String.join(System.lineSeparator(), out) + System.lineSeparator();
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new JdepException("写入 Maven 启动配置失败: " + file, ex);
        }
    }

    private static boolean removeManagedBlock(Path file, String begin, String end) {
        try {
            List<String> existing = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<String> cleaned = stripBlock(existing, begin, end);
            if (cleaned.size() == existing.size()) {
                return false;
            }
            while (!cleaned.isEmpty() && cleaned.get(cleaned.size() - 1).isBlank()) {
                cleaned.remove(cleaned.size() - 1);
            }
            if (cleaned.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Files.writeString(file, String.join(System.lineSeparator(), cleaned) + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            return true;
        } catch (IOException ex) {
            throw new JdepException("移除 Maven 启动配置失败: " + file, ex);
        }
    }

    private static List<String> stripBlock(List<String> lines, String begin, String end) {
        List<String> out = new ArrayList<>();
        boolean skipping = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.equals(begin)) {
                skipping = true;
                continue;
            }
            if (skipping) {
                if (trimmed.equals(end)) {
                    skipping = false;
                }
                continue;
            }
            out.add(line);
        }
        return out;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}

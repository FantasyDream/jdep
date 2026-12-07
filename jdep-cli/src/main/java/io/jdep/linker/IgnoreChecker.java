package io.jdep.linker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public final class IgnoreChecker {
    public record IgnoreStatus(Path gitRoot, Path matchedFile, boolean exclude, boolean global) {
        public boolean ignored() {
            return matchedFile != null;
        }
    }

    public IgnoreStatus check(Path start) {
        Path directory = start.toAbsolutePath().normalize();
        if (Files.isRegularFile(directory)) {
            directory = directory.getParent();
        }
        String root = runGit(directory, null, "rev-parse", "--show-toplevel");
        if (root == null) {
            return new IgnoreStatus(null, null, false, false);
        }
        Path gitRoot = Path.of(root.stripTrailing());
        // No --no-index: an already tracked link must not be reported as ignored.
        String result = runGit(directory, ".dependency\0", "check-ignore", "-v", "-z", "--stdin");
        if (result == null) {
            return new IgnoreStatus(gitRoot, null, false, false);
        }
        String[] match = result.split("\0", -1);
        if (match.length < 5 || match[2].isEmpty() || match[2].startsWith("!")) {
            return new IgnoreStatus(gitRoot, null, false, false);
        }
        Path source = Path.of(match[0]);
        Path matchedFile = gitRoot.resolve(source).normalize();
        boolean exclude = matchedFile.endsWith(Path.of("info", "exclude"));
        boolean global = source.isAbsolute() && !exclude && !matchedFile.startsWith(gitRoot);
        return new IgnoreStatus(gitRoot, matchedFile, exclude, global);
    }

    private static String runGit(Path directory, String input, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        try {
            Process process = new ProcessBuilder(command).directory(directory.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var stdin = process.getOutputStream()) {
                if (input != null) {
                    stdin.write(input.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            try (var stdout = process.getInputStream()) {
                return process.exitValue() == 0 ? new String(stdout.readAllBytes(), StandardCharsets.UTF_8) : null;
            }
        } catch (IOException ex) {
            return null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}

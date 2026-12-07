package io.jdep.setup;

import io.jdep.resolver.Xmls;
import io.jdep.store.HashUtils;
import org.w3c.dom.Element;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class PomFingerprint {
    private PomFingerprint() {
    }

    public static String compute(Path projectDir) {
        if (projectDir == null) {
            return "";
        }
        Path root = findRepoRoot(projectDir);
        if (root == null) {
            return "";
        }
        List<Path> pomFiles = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        walk(root, pomFiles, seen);

        List<Path> inputs = new ArrayList<>(pomFiles);
        Path mavenConfig = root.resolve(".mvn").resolve("maven.config");
        if (Files.isRegularFile(mavenConfig)) {
            inputs.add(mavenConfig);
        }
        Path extensionsXml = root.resolve(".mvn").resolve("extensions.xml");
        if (Files.isRegularFile(extensionsXml)) {
            inputs.add(extensionsXml);
        }
        List<String> entries = new ArrayList<>(inputs.size());
        for (Path file : inputs) {
            try {
                String rel = root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
                byte[] bytes = Files.readAllBytes(file);
                entries.add(rel + ":" + sha256Bytes(bytes));
            } catch (IOException ignored) {
            }
        }
        Collections.sort(entries);
        StringBuilder sb = new StringBuilder();
        for (String entry : entries) {
            sb.append(entry).append('\n');
        }
        return "sha256:" + HashUtils.sha256(sb.toString());
    }

    public static Path findRepoRoot(Path start) {
        Path current = start.toAbsolutePath().normalize();
        if (Files.isRegularFile(current)) {
            current = current.getParent();
        }
        for (int i = 0; i < 20; i++) {
            Path parent = localParentPom(current);
            if (parent == null) {
                return current;
            }
            current = parent.getParent().toAbsolutePath().normalize();
        }
        return current;
    }

    private static void walk(Path dir, List<Path> pomFiles, Set<Path> seen) {
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return;
        }
        Path real = Xmls.real(dir);
        if (!seen.add(real)) {
            return;
        }
        pomFiles.add(pom.toAbsolutePath().normalize());
        Element project;
        try {
            project = Xmls.parse(pom).getDocumentElement();
        } catch (RuntimeException ex) {
            return;
        }
        for (String rel : modulePaths(project)) {
            walk(dir.resolve(rel).normalize(), pomFiles, seen);
        }
    }

    private static List<String> modulePaths(Element project) {
        List<String> paths = new ArrayList<>();
        collectModules(Xmls.child(project, "modules"), paths);
        Element profiles = Xmls.child(project, "profiles");
        for (Element profile : Xmls.children(profiles, "profile")) {
            collectModules(Xmls.child(profile, "modules"), paths);
        }
        return paths;
    }

    private static void collectModules(Element modules, List<String> paths) {
        for (Element m : Xmls.children(modules, "module")) {
            String text = m.getTextContent() == null ? "" : m.getTextContent().trim();
            if (!text.isEmpty()) {
                paths.add(text);
            }
        }
    }

    private static Path localParentPom(Path dir) {
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return null;
        }
        Element root;
        try {
            root = Xmls.parse(pom).getDocumentElement();
        } catch (RuntimeException ex) {
            return null;
        }
        Element parent = Xmls.child(root, "parent");
        if (parent == null) {
            return null;
        }
        String relative = Xmls.text(parent, "relativePath");
        if (relative == null) {
            relative = "../pom.xml";
        }
        if (relative.isBlank()) {
            return null;
        }
        Path candidate = dir.resolve(relative).normalize();
        if (Files.isDirectory(candidate)) {
            candidate = candidate.resolve("pom.xml");
        }
        if (!Files.isRegularFile(candidate)) {
            return null;
        }
        try {
            String expected = Xmls.text(parent, "artifactId");
            String actual = Xmls.text(Xmls.parse(candidate).getDocumentElement(), "artifactId");
            if (expected != null && actual != null && !expected.equals(actual)) {
                return null;
            }
        } catch (RuntimeException ex) {
            return null;
        }
        return candidate;
    }

    private static String sha256Bytes(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}

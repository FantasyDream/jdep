package io.jdep.ext;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class ReactorScanner {
    static final class ScanResult {
        final Path root;
        final Set<String> reactorIdentities;
        final String pomFingerprint;

        ScanResult(Path root, Set<String> reactorIdentities, String pomFingerprint) {
            this.root = root;
            this.reactorIdentities = reactorIdentities;
            this.pomFingerprint = pomFingerprint;
        }
    }

    private ReactorScanner() {
    }

    static ScanResult scan(MavenSession session, Path fallbackRoot) {
        Set<String> identities = new LinkedHashSet<String>();
        List<MavenProject> all = session.getAllProjects();
        if (all != null) {
            for (MavenProject p : all) {
                if (p.getGroupId() != null && p.getArtifactId() != null) {
                    identities.add(p.getGroupId() + ":" + p.getArtifactId());
                }
            }
        }
        Path root = findRepoRoot(fallbackRoot);
        List<Path> pomFiles = new ArrayList<Path>();
        Set<Path> seenDirs = new LinkedHashSet<Path>();
        walk(root, null, identities, pomFiles, seenDirs);
        String pomFingerprint = computePomFingerprint(root, pomFiles);
        return new ScanResult(root, identities, pomFingerprint);
    }

    static Path findRepoRoot(Path start) {
        if (start == null) {
            return null;
        }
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

    private static void walk(Path dir, String inheritedGroup, Set<String> identities,
                             List<Path> pomFiles, Set<Path> seenDirs) {
        if (dir == null) {
            return;
        }
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return;
        }
        Path real = TriggerGuard.real(dir);
        if (!seenDirs.add(real)) {
            return;
        }
        pomFiles.add(pom.toAbsolutePath().normalize());
        Element project = parseRoot(pom);
        if (project == null) {
            return;
        }
        String groupId = text(project, "groupId");
        if (groupId == null || groupId.isEmpty() || groupId.contains("${")) {
            Element parent = child(project, "parent");
            String parentGroup = text(parent, "groupId");
            groupId = parentGroup != null && !parentGroup.contains("${") ? parentGroup : inheritedGroup;
        }
        String artifactId = text(project, "artifactId");
        if (groupId != null && !groupId.isEmpty() && artifactId != null && !artifactId.isEmpty()) {
            identities.add(groupId + ":" + artifactId);
        }
        for (String rel : modulePaths(project)) {
            walk(dir.resolve(rel).normalize(), groupId, identities, pomFiles, seenDirs);
        }
    }

    private static String computePomFingerprint(Path root, List<Path> pomFiles) {
        if (root == null) {
            return "";
        }
        List<Path> inputs = new ArrayList<Path>(pomFiles);
        Path mavenConfig = root.resolve(".mvn").resolve("maven.config");
        if (Files.isRegularFile(mavenConfig)) {
            inputs.add(mavenConfig);
        }
        Path extensionsXml = root.resolve(".mvn").resolve("extensions.xml");
        if (Files.isRegularFile(extensionsXml)) {
            inputs.add(extensionsXml);
        }
        List<String> entries = new ArrayList<String>(inputs.size());
        for (Path file : inputs) {
            try {
                String rel = root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
                byte[] bytes = Files.readAllBytes(file);
                entries.add(rel + ":" + sha256(bytes));
            } catch (Exception ignored) {
            }
        }
        Collections.sort(entries);
        StringBuilder sb = new StringBuilder();
        for (String entry : entries) {
            sb.append(entry).append('\n');
        }
        return "sha256:" + MiniJson.sha256(sb.toString());
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception ex) {
            return "";
        }
    }

    private static List<String> modulePaths(Element project) {
        List<String> paths = new ArrayList<String>();
        collectModules(child(project, "modules"), paths);
        Element profiles = child(project, "profiles");
        for (Element profile : children(profiles, "profile")) {
            collectModules(child(profile, "modules"), paths);
        }
        return paths;
    }

    private static void collectModules(Element modules, List<String> paths) {
        for (Element m : children(modules, "module")) {
            if (m.getTextContent() != null) {
                String v = m.getTextContent().trim();
                if (!v.isEmpty()) {
                    paths.add(v);
                }
            }
        }
    }

    private static Path localParentPom(Path dir) {
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return null;
        }
        Element root = parseRoot(pom);
        Element parent = child(root, "parent");
        if (parent == null) {
            return null;
        }
        String relative = text(parent, "relativePath");
        if (relative == null) {
            relative = "../pom.xml";
        }
        if (relative.trim().isEmpty()) {
            return null;
        }
        Path candidate = dir.resolve(relative).normalize();
        if (Files.isDirectory(candidate)) {
            candidate = candidate.resolve("pom.xml");
        }
        if (!Files.isRegularFile(candidate)) {
            return null;
        }
        Element parentRoot = parseRoot(candidate);
        String expected = text(parent, "artifactId");
        String actual = text(parentRoot, "artifactId");
        if (expected != null && actual != null && !expected.equals(actual)) {
            return null;
        }
        return candidate;
    }

    private static Element parseRoot(Path pom) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setExpandEntityReferences(false);
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignored) {
            }
            Document doc = factory.newDocumentBuilder().parse(pom.toFile());
            return doc.getDocumentElement();
        } catch (Exception ex) {
            return null;
        }
    }

    private static Element child(Element parent, String name) {
        if (parent == null) {
            return null;
        }
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element && name.equals(((Element) node).getTagName())) {
                return (Element) node;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> list = new ArrayList<Element>();
        if (parent == null) {
            return list;
        }
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element && name.equals(((Element) node).getTagName())) {
                list.add((Element) node);
            }
        }
        return list;
    }

    private static String text(Element parent, String name) {
        Element el = child(parent, name);
        if (el == null || el.getTextContent() == null) {
            return null;
        }
        String v = el.getTextContent().trim();
        return v.isEmpty() ? null : v;
    }
}

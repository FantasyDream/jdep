package io.jdep.resolver;

import io.jdep.JdepException;
import io.jdep.model.ModuleDescriptor;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PomModules {
    private PomModules() {
    }

    public record Selection(Path root, List<ModuleDescriptor> all, List<ModuleDescriptor> targets) {
    }

    public static Selection select(Path start, String moduleFilter) {
        return select(start, moduleFilter, List.of(), null);
    }

    public static Selection select(Path start, String moduleFilter, List<String> activeProfiles, Path localRepository) {
        Path normalized = start.toAbsolutePath().normalize();
        if (Files.isRegularFile(normalized)) {
            normalized = normalized.getParent();
        }
        if (!Files.isRegularFile(normalized.resolve("pom.xml"))) {
            throw new JdepException("未找到 pom.xml: " + normalized);
        }
        Path root = mavenRoot(normalized);
        List<ModuleDescriptor> all = discover(root, activeProfiles, localRepository);
        List<ModuleDescriptor> targets = new ArrayList<>();
        for (ModuleDescriptor module : all) {
            if (!"pom".equals(module.packaging())) {
                targets.add(module);
            }
        }
        Path startReal = Xmls.real(normalized);
        Path rootReal = Xmls.real(root);
        if (!startReal.equals(rootReal)) {
            targets = targets.stream()
                    .filter(module -> Xmls.real(module.baseDir()).equals(startReal))
                    .toList();
            if (targets.isEmpty()) {
                throw new JdepException("目录不是可同步的 Java 模块: " + normalized);
            }
        }
        if (moduleFilter != null && !moduleFilter.isBlank()) {
            targets = targets.stream()
                    .filter(module -> module.artifactId().equals(moduleFilter))
                    .toList();
            if (targets.isEmpty()) {
                throw new JdepException("未找到模块: " + moduleFilter);
            }
        }
        if (targets.isEmpty()) {
            throw new JdepException("没有可同步的 Java 模块: " + root);
        }
        return new Selection(root, all, targets);
    }

    public static int resolveJavaVersion(Path moduleDir, int fallback, Path localRepository) {
        if (localRepository == null || !Files.isDirectory(localRepository)) {
            return fallback;
        }
        Path pom = moduleDir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return fallback;
        }
        int detected = detectJavaFromChain(pom, localRepository, 0, new HashMap<>());
        return detected > 0 ? detected : fallback;
    }

    public static List<ModuleDescriptor> discover(Path root, List<String> activeProfiles, Path localRepository) {
        List<ModuleDescriptor> modules = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        ProfileFilter filter = ProfileFilter.of(activeProfiles);
        walk(root, null, 8, false, filter, localRepository, modules, seen);
        return modules;
    }

    private static void walk(Path dir, String inheritedGroup, int inheritedJava, boolean inheritedJavaExplicit,
                             ProfileFilter profiles, Path localRepository,
                             List<ModuleDescriptor> modules, Set<Path> seen) {
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return;
        }
        Path real = Xmls.real(dir);
        if (!seen.add(real)) {
            return;
        }
        Document document = Xmls.parse(pom);
        Element project = document.getDocumentElement();
        String groupId = Xmls.text(project, "groupId");
        if (groupId == null || groupId.isBlank() || groupId.contains("${")) {
            Element parent = Xmls.child(project, "parent");
            String parentGroup = Xmls.text(parent, "groupId");
            groupId = parentGroup != null && !parentGroup.contains("${") ? parentGroup : inheritedGroup;
        }
        if (groupId == null || groupId.isBlank()) {
            groupId = "unknown";
        }
        String artifactId = Xmls.text(project, "artifactId");
        if (artifactId == null || artifactId.isBlank()) {
            throw new JdepException("POM 缺少 artifactId: " + pom);
        }
        String packaging = Xmls.text(project, "packaging");
        if (packaging == null || packaging.isBlank() || packaging.contains("${")) {
            packaging = "jar";
        }
        int localJava = javaVersion(project, readProperties(project));
        int javaVersion = localJava > 0 ? localJava : inheritedJava;
        boolean explicit = localJava > 0 || inheritedJavaExplicit;
        if (!explicit && localRepository != null) {
            int remoteJava = detectJavaFromChain(pom, localRepository, 0, new HashMap<>());
            if (remoteJava > 0) {
                javaVersion = remoteJava;
                explicit = true;
            }
        }
        ModuleDescriptor module = new ModuleDescriptor(groupId, artifactId, packaging, dir.toAbsolutePath().normalize(), javaVersion, explicit);
        modules.add(module);
        for (String relative : modulePaths(project, profiles)) {
            walk(dir.resolve(relative).normalize(), groupId, javaVersion, explicit, profiles, localRepository, modules, seen);
        }
    }

    private static List<String> modulePaths(Element project, ProfileFilter profiles) {
        List<String> paths = new ArrayList<>();
        collectModules(Xmls.child(project, "modules"), paths);
        Element profilesEl = Xmls.child(project, "profiles");
        for (Element profile : Xmls.children(profilesEl, "profile")) {
            if (profiles.isActive(profile)) {
                collectModules(Xmls.child(profile, "modules"), paths);
            }
        }
        return paths;
    }

    private static void collectModules(Element modules, List<String> paths) {
        for (Element module : Xmls.children(modules, "module")) {
            String value = module.getTextContent() == null ? "" : module.getTextContent().trim();
            if (!value.isEmpty()) {
                paths.add(value);
            }
        }
    }

    private static int detectJavaFromChain(Path pom, Path localRepository, int depth, Map<String, String> childProps) {
        if (depth > 10 || !Files.isRegularFile(pom)) {
            return -1;
        }
        Element project;
        try {
            project = Xmls.parse(pom).getDocumentElement();
        } catch (RuntimeException ex) {
            return -1;
        }
        Map<String, String> merged = readProperties(project);
        merged.putAll(childProps);
        int local = javaVersion(project, merged);
        if (local > 0) {
            return local;
        }
        Element parent = Xmls.child(project, "parent");
        if (parent == null) {
            return -1;
        }
        Path nextPom = localParentPom(pom.getParent(), parent);
        if (nextPom == null && localRepository != null) {
            String group = resolveProp(Xmls.text(parent, "groupId"), merged);
            String artifact = resolveProp(Xmls.text(parent, "artifactId"), merged);
            String version = resolveProp(Xmls.text(parent, "version"), merged);
            if (group != null && artifact != null && version != null
                    && !group.contains("${") && !artifact.contains("${") && !version.contains("${")) {
                Path candidate = localRepository
                        .resolve(group.replace('.', '/'))
                        .resolve(artifact)
                        .resolve(version)
                        .resolve(artifact + "-" + version + ".pom");
                if (Files.isRegularFile(candidate)) {
                    nextPom = candidate;
                }
            }
        }
        return nextPom == null ? -1 : detectJavaFromChain(nextPom, localRepository, depth + 1, merged);
    }

    private static Map<String, String> readProperties(Element project) {
        Map<String, String> props = new HashMap<>();
        Element properties = Xmls.child(project, "properties");
        if (properties == null) {
            return props;
        }
        var children = properties.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            var node = children.item(i);
            if (node instanceof Element el) {
                String text = el.getTextContent();
                if (text != null && !text.isBlank()) {
                    props.put(el.getTagName(), text.trim());
                }
            }
        }
        return props;
    }

    private static int javaVersion(Element project, Map<String, String> props) {
        for (String key : List.of("maven.compiler.release", "maven.compiler.source", "java.version", "maven.compiler.target")) {
            String raw = resolveProp(props.get(key), props);
            int parsed = parseJava(raw);
            if (parsed > 0) {
                return parsed;
            }
        }
        return -1;
    }

    private static String resolveProp(String raw, Map<String, String> props) {
        if (raw == null) {
            return null;
        }
        String current = raw.trim();
        for (int i = 0; i < 5 && current.startsWith("${") && current.endsWith("}"); i++) {
            String key = current.substring(2, current.length() - 1).trim();
            String value = props.get(key);
            if (value == null) {
                break;
            }
            current = value;
        }
        return current;
    }

    static int parseJava(String raw) {
        if (raw == null || raw.isBlank() || raw.contains("${")) {
            return -1;
        }
        String value = raw.trim();
        if (value.startsWith("1.")) {
            value = value.substring(2);
        }
        int dot = value.indexOf('.');
        if (dot > 0) {
            value = value.substring(0, dot);
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static Path mavenRoot(Path start) {
        Path current = start;
        for (int i = 0; i < 20; i++) {
            Path parentPom = parentPom(current);
            if (parentPom == null) {
                return current;
            }
            current = parentPom.getParent().toAbsolutePath().normalize();
        }
        return current;
    }

    private static Path parentPom(Path dir) {
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return null;
        }
        Element parent = Xmls.child(Xmls.parse(pom).getDocumentElement(), "parent");
        if (parent == null) {
            return null;
        }
        return localParentPom(dir, parent);
    }

    private static Path localParentPom(Path dir, Element parent) {
        if (dir == null) {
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
        String expected = Xmls.text(parent, "artifactId");
        String actual = Xmls.text(Xmls.parse(candidate).getDocumentElement(), "artifactId");
        if (expected != null && actual != null && !expected.equals(actual)) {
            return null;
        }
        return candidate;
    }

    private record ProfileFilter(Set<String> enabled, Set<String> disabled) {
        static ProfileFilter of(List<String> profiles) {
            Set<String> enabled = new LinkedHashSet<>();
            Set<String> disabled = new LinkedHashSet<>();
            if (profiles != null) {
                for (String item : profiles) {
                    if (item == null || item.isBlank()) {
                        continue;
                    }
                    String trimmed = item.trim();
                    if (trimmed.startsWith("!") || trimmed.startsWith("-")) {
                        disabled.add(trimmed.substring(1).trim());
                    } else if (trimmed.startsWith("+")) {
                        enabled.add(trimmed.substring(1).trim());
                    } else {
                        enabled.add(trimmed);
                    }
                }
            }
            return new ProfileFilter(enabled, disabled);
        }

        boolean isActive(Element profile) {
            String id = Xmls.text(profile, "id");
            if (id != null && disabled.contains(id)) {
                return false;
            }
            if (id != null && enabled.contains(id)) {
                return true;
            }
            Element activation = Xmls.child(profile, "activation");
            return enabled.isEmpty() && "true".equalsIgnoreCase(Xmls.text(activation, "activeByDefault"));
        }
    }
}

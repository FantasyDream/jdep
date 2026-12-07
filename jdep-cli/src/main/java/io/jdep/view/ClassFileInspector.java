package io.jdep.view;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

public final class ClassFileInspector {
    public record ClassEntry(
            String binaryName,
            String sourceRelativePath,
            boolean inner,
            boolean moduleInfo,
            boolean packageInfo
    ) {
    }

    public List<ClassEntry> inspect(Path jar, int javaVersion) throws IOException {
        List<ClassEntry> entries = new ArrayList<>();
        try (JarFile file = open(jar, javaVersion)) {
            Map<String, String> classNames = new LinkedHashMap<>();
            for (JarEntry entry : file.versionedStream().toList()) {
                String name = baseName(entry.getName());
                if (!entry.isDirectory() && name.endsWith(".class") && !name.startsWith("META-INF/")) {
                    classNames.putIfAbsent(name, name);
                }
            }
            for (String name : classNames.keySet()) {
                JarEntry entry = file.getJarEntry(name);
                if (entry == null) {
                    continue;
                }
                String binary = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                if ("module-info".equals(binary) || binary.endsWith(".module-info")) {
                    entries.add(new ClassEntry(binary, "module-info.java", false, true, false));
                    continue;
                }
                boolean packageInfo = binary.endsWith(".package-info");
                int dollar = binary.indexOf('$');
                boolean inner = dollar >= 0;
                String outer = inner ? binary.substring(0, dollar) : binary;
                String outerSimple = simpleName(outer);
                String fallback = outerSimple + ".java";
                String sourceName = fallback;
                try (InputStream in = file.getInputStream(entry)) {
                    sourceName = sanitize(ClassFiles.sourceFileName(in), fallback);
                } catch (IOException ex) {
                    sourceName = fallback;
                }
                String packagePath = outer.contains(".")
                        ? outer.substring(0, outer.lastIndexOf('.')).replace('.', '/') + "/"
                        : "";
                entries.add(new ClassEntry(binary, packagePath + sourceName, inner, false, packageInfo));
            }
        }
        return entries;
    }

    static String baseName(String name) {
        String prefix = "META-INF/versions/";
        if (!name.startsWith(prefix)) {
            return name;
        }
        int slash = name.indexOf('/', prefix.length());
        if (slash < 0 || slash == name.length() - 1) {
            return name;
        }
        return name.substring(slash + 1);
    }

    static JarFile open(Path jar, int javaVersion) throws IOException {
        String version = javaVersion <= 8 ? "8" : Integer.toString(javaVersion);
        return new JarFile(jar.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse(version));
    }

    static String sanitize(String sourceFile, String fallback) {
        if (sourceFile == null || sourceFile.isBlank()) {
            return fallback;
        }
        String name = sourceFile.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.isBlank() || name.contains("..") || !name.endsWith(".java")) {
            return fallback;
        }
        return name;
    }

    private static String simpleName(String binaryName) {
        int dot = binaryName.lastIndexOf('.');
        return dot >= 0 ? binaryName.substring(dot + 1) : binaryName;
    }
}

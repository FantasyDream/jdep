package io.jdep.source;

import io.jdep.JdepException;
import io.jdep.config.JdepConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ZipExtractor {
    private final JdepConfig config;

    public ZipExtractor(JdepConfig config) {
        this.config = config;
    }

    public int extractSources(Path zip, Path destination) {
        int files = 0;
        long total = 0;
        int entries = 0;
        try (ZipFile file = new ZipFile(zip.toFile(), StandardCharsets.UTF_8)) {
            var enumeration = file.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry entry = enumeration.nextElement();
                entries++;
                if (entries > config.maxZipEntries()) {
                    throw new JdepException("压缩包条目过多: " + zip);
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (unsafe(name) || !wanted(name)) {
                    continue;
                }
                Path target = destination.resolve(name).normalize();
                if (!target.startsWith(destination)) {
                    throw new JdepException("压缩包路径越界: " + name);
                }
                Files.createDirectories(target.getParent());
                long written = 0;
                try (InputStream in = file.getInputStream(entry); OutputStream out = Files.newOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        written += read;
                        total += read;
                        if (written > config.maxEntryBytes() || total > config.maxZipBytes()) {
                            throw new JdepException("压缩包超过体积限制: " + zip);
                        }
                        out.write(buffer, 0, read);
                    }
                }
                files++;
            }
        } catch (IOException ex) {
            throw new JdepException("解压失败: " + zip + " (" + ex.getMessage() + ")", ex);
        }
        return files;
    }

    static boolean wanted(String name) {
        String normalized = name.replace('\\', '/');
        if (normalized.endsWith(".java")) {
            return true;
        }
        String base = normalized.substring(normalized.lastIndexOf('/') + 1).toUpperCase(Locale.ROOT);
        boolean root = !normalized.contains("/") || normalized.startsWith("META-INF/");
        return root && (base.equals("LICENSE") || base.equals("NOTICE") || base.equals("COPYING")
                || base.startsWith("LICENSE.") || base.startsWith("NOTICE.") || base.startsWith("COPYING."));
    }

    static boolean unsafe(String name) {
        if (name == null || name.isBlank()) {
            return true;
        }
        String normalized = name.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains(":")) {
            return true;
        }
        for (String part : normalized.split("/")) {
            if ("..".equals(part)) {
                return true;
            }
        }
        return false;
    }
}

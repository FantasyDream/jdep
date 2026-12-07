package io.jdep;

import picocli.CommandLine.IVersionProvider;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

public final class BuildInfo implements IVersionProvider {
    private static final Properties VERSIONS = loadVersions();

    @Override
    public String[] getVersion() {
        return new String[]{"jdep " + VERSIONS.getProperty("jdep.version")};
    }

    public static String vineflowerVersion() {
        return VERSIONS.getProperty("vineflower.version");
    }

    private static Properties loadVersions() {
        try (InputStream resource = BuildInfo.class.getResourceAsStream("/META-INF/jdep/build.properties")) {
            if (resource == null) {
                throw new IllegalStateException("JDep 构建版本资源缺失");
            }
            Properties versions = new Properties();
            versions.load(resource);
            return versions;
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取 JDep 构建版本", ex);
        }
    }
}

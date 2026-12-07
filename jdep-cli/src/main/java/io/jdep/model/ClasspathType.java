package io.jdep.model;

import io.jdep.JdepException;

public enum ClasspathType {
    COMPILE,
    RUNTIME,
    TEST;

    public static ClasspathType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return COMPILE;
        }
        try {
            return ClasspathType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new JdepException("不支持的 scope: " + raw + "（可选 compile、runtime、test）");
        }
    }

    public String mavenIncludeScope() {
        return name().toLowerCase();
    }
}

package io.jdep.source.decompiler;

import io.jdep.BuildInfo;

public final class DecompilerInfo {
    public static final String NAME = "vineflower";
    public static final String VERSION = BuildInfo.vineflowerVersion();
    public static final String OPTIONS_ID = "v2";

    private DecompilerInfo() {
    }

    public static String strategy() {
        return "DECOMPILED:" + NAME + ":" + VERSION + ":" + OPTIONS_ID;
    }
}

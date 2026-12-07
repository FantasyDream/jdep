package io.jdep;

public final class Log {
    public static volatile boolean verbose;

    private Log() {
    }

    public static void info(String message) {
        System.err.println(message);
    }

    public static void warn(String message) {
        System.err.println(message);
    }

    public static void debug(String message) {
        if (verbose) {
            System.err.println(message);
        }
    }
}

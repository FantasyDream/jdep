package io.jdep;

public final class JdepException extends RuntimeException {
    public JdepException(String message) {
        super(message);
    }

    public JdepException(String message, Throwable cause) {
        super(message, cause);
    }
}

package io.jdep.model;

public record FetchOutcome(boolean attempted, boolean blocked, String reason) {
    public static FetchOutcome skipped() {
        return new FetchOutcome(false, false, null);
    }
}

package io.jdep.model;

import java.util.List;

public record ViewConflict(String path, String kept, List<String> discarded) {
    public ViewConflict {
        discarded = List.copyOf(discarded);
    }
}

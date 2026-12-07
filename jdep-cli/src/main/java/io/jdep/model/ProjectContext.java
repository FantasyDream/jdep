package io.jdep.model;

import java.nio.file.Path;
import java.util.List;

public record ProjectContext(
        Path projectDir,
        ClasspathType scope,
        List<String> profiles,
        boolean offline,
        boolean force,
        String module,
        List<String> mavenArgs,
        boolean strictMaven,
        boolean autoMode
) {
    public ProjectContext(
            Path projectDir,
            ClasspathType scope,
            List<String> profiles,
            boolean offline,
            boolean force,
            String module,
            List<String> mavenArgs
    ) {
        this(projectDir, scope, profiles, offline, force, module, mavenArgs, false, false);
    }

    public ProjectContext {
        profiles = profiles == null ? List.of() : List.copyOf(profiles);
        mavenArgs = mavenArgs == null ? List.of() : List.copyOf(mavenArgs);
    }
}

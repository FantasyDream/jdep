package io.jdep.resolver;

import io.jdep.model.FetchOutcome;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedProject;

import java.nio.file.Path;
import java.util.List;

public interface BuildSystem {
    String name();

    List<ModuleDescriptor> discover(Path projectDir, String moduleFilter);

    ResolvedProject resolve(ProjectContext context);

    FetchOutcome fetchSources(ResolvedProject project, ProjectContext context);
}

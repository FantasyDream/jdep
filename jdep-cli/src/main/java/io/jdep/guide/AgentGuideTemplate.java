package io.jdep.guide;

public final class AgentGuideTemplate {
    public static final String TEXT = """
            ## Java Dependency Sources

            External Java dependency sources are available under the read-only `.dependency/` directory of each Java module.

            Resolve fully qualified Java class names directly to source paths.

            Example:

            org.springframework.jdbc.core.JdbcTemplate

            → .dependency/org/springframework/jdbc/core/JdbcTemplate.java

            Inner classes use the enclosing source file:

            com.example.Outer$Inner

            → .dependency/com/example/Outer.java

            Do not recursively scan or index `.dependency/` by default.

            Read only dependency sources relevant to the task.

            Do not modify dependency sources.

            Consult `.dependency/.jdep/aliases.json` when a class does not use its own file name.
            Consult `.dependency/.jdep/conflicts.json` when a path has conflicting origins.
            Consult `.dependency/.jdep/manifest.json` when a source file cannot be found.
            """;

    private AgentGuideTemplate() {
    }
}

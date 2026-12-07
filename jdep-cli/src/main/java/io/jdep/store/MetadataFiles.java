package io.jdep.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.jdep.JdepException;
import io.jdep.model.ResolvedSnapshot;
import io.jdep.model.SourceMetadata;
import io.jdep.model.SourceStatus;
import io.jdep.model.SourceType;
import io.jdep.model.ViewAlias;
import io.jdep.model.ViewArtifact;
import io.jdep.model.ViewConflict;
import io.jdep.model.ViewManifest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class MetadataFiles {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MetadataFiles() {
    }

    public static void writeMetadata(Path file, SourceMetadata metadata) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("coordinate", metadata.coordinate());
        node.put("sourceType", metadata.sourceType().name());
        node.put("binaryHash", metadata.binaryHash());
        node.put("sourceHash", metadata.sourceHash());
        if (metadata.decompiler() != null) {
            node.put("decompiler", metadata.decompiler());
        }
        if (metadata.decompilerVersion() != null) {
            node.put("decompilerVersion", metadata.decompilerVersion());
        }
        node.put("status", metadata.status().name());
        if (metadata.reason() != null) {
            node.put("reason", metadata.reason());
        }
        if (metadata.cacheKey() != null) {
            node.put("cacheKey", metadata.cacheKey());
        }
        if (metadata.lastUsedAt() != null) {
            node.put("lastUsedAt", metadata.lastUsedAt());
        }
        write(file, node);
    }

    public static SourceMetadata readMetadata(Path file) {
        JsonNode node = read(file);
        return new SourceMetadata(
                text(node, "coordinate"),
                SourceType.valueOf(text(node, "sourceType")),
                text(node, "binaryHash"),
                text(node, "sourceHash"),
                optional(node, "decompiler"),
                optional(node, "decompilerVersion"),
                SourceStatus.valueOf(text(node, "status")),
                optional(node, "reason"),
                optional(node, "cacheKey"),
                optional(node, "lastUsedAt")
        );
    }

    public static void writeManifest(Path file, ViewManifest manifest) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("schemaVersion", manifest.schemaVersion());
        node.put("classpathHash", manifest.classpathHash());
        node.put("classpathType", manifest.classpathType());
        node.put("javaVersion", manifest.javaVersion());
        node.put("status", manifest.status());
        ArrayNode artifacts = node.putArray("artifacts");
        for (ViewArtifact artifact : manifest.artifacts()) {
            ObjectNode item = artifacts.addObject();
            item.put("coordinate", artifact.coordinate());
            item.put("sourceType", artifact.sourceType());
            item.put("contentHash", artifact.contentHash());
            item.put("status", artifact.status());
            if (artifact.cacheKey() != null) {
                item.put("cacheKey", artifact.cacheKey());
            }
            if (artifact.reason() != null) {
                item.put("reason", artifact.reason());
            }
        }
        write(file, node);
    }

    public static ViewManifest readManifest(Path file) {
        JsonNode node = read(file);
        List<ViewArtifact> artifacts = new ArrayList<>();
        for (JsonNode item : node.withArray("artifacts")) {
            artifacts.add(new ViewArtifact(
                    text(item, "coordinate"),
                    text(item, "sourceType"),
                    text(item, "contentHash"),
                    text(item, "status"),
                    optional(item, "cacheKey"),
                    optional(item, "reason")
            ));
        }
        return new ViewManifest(
                node.path("schemaVersion").asInt(1),
                text(node, "classpathHash"),
                text(node, "classpathType"),
                node.path("javaVersion").asInt(8),
                text(node, "status"),
                artifacts
        );
    }

    public static void writeConflicts(Path file, List<ViewConflict> conflicts) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode array = node.putArray("conflicts");
        for (ViewConflict conflict : conflicts) {
            ObjectNode item = array.addObject();
            item.put("path", conflict.path());
            item.put("kept", conflict.kept());
            ArrayNode discarded = item.putArray("discarded");
            conflict.discarded().forEach(discarded::add);
        }
        write(file, node);
    }

    public static void writeAliases(Path file, List<ViewAlias> aliases) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode array = node.putArray("aliases");
        for (ViewAlias alias : aliases) {
            ObjectNode item = array.addObject();
            item.put("className", alias.className());
            item.put("path", alias.path());
        }
        write(file, node);
    }

    public record ProjectRecord(
            String modulePath,
            String module,
            String view,
            String updatedAt,
            String scope,
            String fastFingerprint,
            String pomFingerprint,
            List<String> lastMavenArgs,
            String lastJavaHome,
            String syncState,
            String lastTrigger,
            String lastError
    ) {
        public ProjectRecord {
            lastMavenArgs = lastMavenArgs == null ? List.of() : List.copyOf(lastMavenArgs);
        }

        public ProjectRecord withStatus(String nextState, String trigger, String error, String time) {
            return new ProjectRecord(
                    modulePath, module, view, time == null ? updatedAt : time,
                    scope, fastFingerprint, pomFingerprint, lastMavenArgs, lastJavaHome,
                    nextState, trigger == null ? lastTrigger : trigger, error
            );
        }
    }

    public static void writeProject(Path file, ProjectRecord record) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("modulePath", record.modulePath());
        node.put("module", record.module());
        node.put("view", record.view());
        node.put("updatedAt", record.updatedAt());
        if (record.scope() != null) {
            node.put("scope", record.scope());
        }
        if (record.fastFingerprint() != null) {
            node.put("fastFingerprint", record.fastFingerprint());
        }
        if (record.pomFingerprint() != null) {
            node.put("pomFingerprint", record.pomFingerprint());
        }
        if (record.lastMavenArgs() != null && !record.lastMavenArgs().isEmpty()) {
            ArrayNode args = node.putArray("lastMavenArgs");
            record.lastMavenArgs().forEach(args::add);
        }
        if (record.lastJavaHome() != null) {
            node.put("lastJavaHome", record.lastJavaHome());
        }
        if (record.syncState() != null) {
            node.put("syncState", record.syncState());
        }
        if (record.lastTrigger() != null) {
            node.put("lastTrigger", record.lastTrigger());
        }
        if (record.lastError() != null) {
            node.put("lastError", record.lastError());
        }
        write(file, node);
    }

    public static ProjectRecord readProject(Path file) {
        JsonNode node = read(file);
        List<String> args = new ArrayList<>();
        JsonNode arr = node.get("lastMavenArgs");
        if (arr != null && arr.isArray()) {
            for (JsonNode item : arr) {
                if (item.isTextual()) {
                    args.add(item.asText());
                }
            }
        }
        return new ProjectRecord(
                text(node, "modulePath"),
                text(node, "module"),
                text(node, "view"),
                text(node, "updatedAt"),
                optional(node, "scope"),
                optional(node, "fastFingerprint"),
                optional(node, "pomFingerprint"),
                args,
                optional(node, "lastJavaHome"),
                optional(node, "syncState"),
                optional(node, "lastTrigger"),
                optional(node, "lastError")
        );
    }

    public static ResolvedSnapshot readSnapshot(Path file) {
        JsonNode node = read(file);
        List<String> profiles = new ArrayList<>();
        for (JsonNode p : node.withArray("activeProfiles")) {
            if (p.isTextual() && !p.asText().isBlank()) {
                profiles.add(p.asText());
            }
        }
        List<ResolvedSnapshot.SnapshotModule> modules = new ArrayList<>();
        for (JsonNode mod : node.withArray("modules")) {
            List<ResolvedSnapshot.SnapshotArtifact> artifacts = new ArrayList<>();
            for (JsonNode art : mod.withArray("artifacts")) {
                artifacts.add(new ResolvedSnapshot.SnapshotArtifact(
                        text(art, "groupId"),
                        text(art, "artifactId"),
                        text(art, "version"),
                        text(art, "classifier"),
                        text(art, "type"),
                        text(art, "scope"),
                        text(art, "jar"),
                        art.path("reactor").asBoolean(false)
                ));
            }
            modules.add(new ResolvedSnapshot.SnapshotModule(
                    text(mod, "groupId"),
                    text(mod, "artifactId"),
                    text(mod, "baseDir"),
                    mod.path("javaVersion").asInt(8),
                    text(mod, "scope"),
                    optional(mod, "fastFingerprint"),
                    optional(mod, "pomFingerprint"),
                    artifacts
            ));
        }
        return new ResolvedSnapshot(
                node.path("schemaVersion").asInt(1),
                optional(node, "generatedAt"),
                optional(node, "trigger"),
                text(node, "projectRoot"),
                node.path("offline").asBoolean(false),
                optional(node, "javaHome"),
                optional(node, "mavenExecutable"),
                optional(node, "localRepository"),
                optional(node, "userSettingsFile"),
                optional(node, "globalSettingsFile"),
                profiles,
                modules
        );
    }

    public static void writePending(Path file, String snapshotPath, String updatedAt) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("snapshotPath", snapshotPath);
        node.put("updatedAt", updatedAt);
        write(file, node);
    }

    public static String readPendingSnapshotPath(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        JsonNode node = read(file);
        return optional(node, "snapshotPath");
    }

    public record SetupRecord(
            String jdepBin,
            String jdepHome,
            String extJar,
            String extSha256,
            String mavenRcFile,
            String globalIgnoreFile,
            List<String> libExtTargets,
            boolean gitHookInstalled,
            List<String> gitHookDirectories,
            String updatedAt
    ) {
        public SetupRecord {
            libExtTargets = libExtTargets == null ? List.of() : List.copyOf(libExtTargets);
            gitHookDirectories = gitHookDirectories == null ? List.of() : List.copyOf(gitHookDirectories);
        }
    }

    public static void writeSetup(Path file, SetupRecord record) {
        ObjectNode node = MAPPER.createObjectNode();
        if (record.jdepBin() != null) node.put("jdepBin", record.jdepBin());
        if (record.jdepHome() != null) node.put("jdepHome", record.jdepHome());
        if (record.extJar() != null) node.put("extJar", record.extJar());
        if (record.extSha256() != null) node.put("extSha256", record.extSha256());
        if (record.mavenRcFile() != null) node.put("mavenRcFile", record.mavenRcFile());
        if (record.globalIgnoreFile() != null) node.put("globalIgnoreFile", record.globalIgnoreFile());
        ArrayNode libExt = node.putArray("libExtTargets");
        record.libExtTargets().forEach(libExt::add);
        node.put("gitHookInstalled", record.gitHookInstalled());
        ArrayNode hooks = node.putArray("gitHookDirectories");
        record.gitHookDirectories().forEach(hooks::add);
        if (record.updatedAt() != null) node.put("updatedAt", record.updatedAt());
        write(file, node);
    }

    public static SetupRecord readSetup(Path file) {
        JsonNode node = read(file);
        return new SetupRecord(
                optional(node, "jdepBin"),
                optional(node, "jdepHome"),
                optional(node, "extJar"),
                optional(node, "extSha256"),
                optional(node, "mavenRcFile"),
                optional(node, "globalIgnoreFile"),
                readStringList(node.path("libExtTargets")),
                node.path("gitHookInstalled").asBoolean(false),
                readStringList(node.path("gitHookDirectories")),
                optional(node, "updatedAt")
        );
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isTextual() && !item.asText().isBlank()) {
                values.add(item.asText());
            }
        }
        return values;
    }

    private static void write(Path file, ObjectNode node) {
        try {
            Files.createDirectories(file.getParent());
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), node);
        } catch (IOException ex) {
            throw new JdepException("写入元数据失败: " + file, ex);
        }
    }

    private static JsonNode read(Path file) {
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException ex) {
            throw new JdepException("读取元数据失败: " + file, ex);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText();
    }

    private static String optional(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
    }
}

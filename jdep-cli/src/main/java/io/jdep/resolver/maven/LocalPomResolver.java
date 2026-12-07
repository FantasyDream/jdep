package io.jdep.resolver.maven;

import io.jdep.Log;
import io.jdep.model.ClasspathType;
import io.jdep.model.ModuleDescriptor;
import io.jdep.model.ProjectContext;
import io.jdep.model.ResolvedArtifact;
import io.jdep.model.ResolvedModule;
import io.jdep.model.ResolvedProject;
import io.jdep.resolver.PomModules;
import io.jdep.resolver.PomModules.Selection;
import io.jdep.resolver.Xmls;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LocalPomResolver {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");
    private static final Set<String> JAR_PACKAGINGS = Set.of(
            "jar", "bundle", "maven-plugin", "eclipse-plugin", "ejb", "hk2-jar", "orbit", "scala-jar"
    );

    private LocalPomResolver() {
    }

    public static Optional<ResolvedProject> tryResolve(ProjectContext context, Selection selection, Path localRepo) {
        if (context.strictMaven()
                || MavenInvocation.hasExplicitUpdateSnapshots(context.mavenArgs())
                || MavenInvocation.hasComplexSelection(context.mavenArgs())) {
            return Optional.empty();
        }
        if (localRepo == null || !Files.isDirectory(localRepo)) {
            return Optional.empty();
        }
        if (Files.isRegularFile(selection.root().resolve(".mvn").resolve("extensions.xml"))) {
            return Optional.empty();
        }
        List<String> profiles = MavenInvocation.effectiveProfiles(context, selection.root());
        Map<String, String> cliProps = MavenInvocation.effectiveProperties(context, selection.root());
        ProfileSpec profileSpec = ProfileSpec.of(profiles);
        int projectJava = selection.targets().isEmpty() ? 17 : selection.targets().get(0).javaVersion();
        String effectiveJdk = detectEffectiveJdk(projectJava);
        Engine engine = new Engine(localRepo, cliProps, profileSpec, effectiveJdk);

        try {
            Map<String, ModuleDescriptor> reactorById = new LinkedHashMap<>();
            for (ModuleDescriptor m : selection.all()) {
                reactorById.put(m.identity(), m);
            }
            Map<String, EffectivePom> reactorPoms = new HashMap<>();
            for (ModuleDescriptor m : selection.all()) {
                EffectivePom ep = engine.loadLocalPom(m.baseDir().resolve("pom.xml"));
                reactorPoms.put(m.identity(), ep);
            }

            List<ResolvedModule> resolvedModules = new ArrayList<>();
            for (ModuleDescriptor target : selection.targets()) {
                EffectivePom modulePom = reactorPoms.get(target.identity());
                if (modulePom == null) {
                    modulePom = engine.loadLocalPom(target.baseDir().resolve("pom.xml"));
                }
                List<ResolvedArtifact> artifacts = engine.resolveModule(
                        modulePom, context.scope(), reactorById, reactorPoms);
                int javaVersion = target.javaVersionExplicit()
                        ? target.javaVersion()
                        : PomModules.resolveJavaVersion(target.baseDir(), target.javaVersion(), localRepo);
                Log.info(target.artifactId() + " 本地快速解析到 " + artifacts.size() + " 个依赖");
                resolvedModules.add(new ResolvedModule(
                        modulePom.groupId,
                        modulePom.artifactId,
                        target.baseDir(),
                        javaVersion,
                        artifacts
                ));
            }
            return Optional.of(new ResolvedProject(selection.root(), resolvedModules));
        } catch (FallbackException ex) {
            Log.debug("本地快速 POM 解析回退 Maven: " + ex.getMessage());
            return Optional.empty();
        } catch (RuntimeException ex) {
            Log.debug("本地快速 POM 解析异常回退 Maven: " + ex.getMessage());
            return Optional.empty();
        }
    }

    private static String detectEffectiveJdk(int projectJava) {
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isBlank()) {
            Path releaseFile = Path.of(javaHome, "release");
            if (Files.isRegularFile(releaseFile)) {
                try {
                    for (String line : Files.readAllLines(releaseFile)) {
                        if (line.startsWith("JAVA_VERSION=")) {
                            String v = line.substring("JAVA_VERSION=".length()).trim().replace("\"", "");
                            if (!v.isBlank()) {
                                return v;
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return projectJava <= 8 ? "1." + projectJava + ".0" : projectJava + ".0.0";
    }

    private static final class FallbackException extends RuntimeException {
        FallbackException(String message) {
            super(message, null, false, false);
        }
    }

    private static final class Engine {
        private final Path localRepo;
        private final Map<String, String> cliProps;
        private final ProfileSpec profiles;
        private final String effectiveJdk;
        private final Map<Path, RawPom> rawCache = new HashMap<>();
        private final Map<Path, EffectivePom> effectiveCache = new HashMap<>();

        Engine(Path localRepo, Map<String, String> cliProps, ProfileSpec profiles, String effectiveJdk) {
            this.localRepo = localRepo;
            this.cliProps = cliProps;
            this.profiles = profiles;
            this.effectiveJdk = effectiveJdk;
        }

        EffectivePom loadLocalPom(Path pomFile) {
            return loadEffective(pomFile.toAbsolutePath().normalize(), 0);
        }

        EffectivePom loadRepoPom(String groupId, String artifactId, String version) {
            Path file = repoPom(groupId, artifactId, version);
            if (!Files.isRegularFile(file)) {
                throw new FallbackException("缺失本地 POM: " + groupId + ":" + artifactId + ":" + version);
            }
            return loadEffective(file, 0);
        }

        private Path repoPom(String groupId, String artifactId, String version) {
            return localRepo
                    .resolve(groupId.replace('.', '/'))
                    .resolve(artifactId)
                    .resolve(version)
                    .resolve(artifactId + "-" + version + ".pom");
        }

        private Path repoArtifact(String groupId, String artifactId, String version, String type, String classifier) {
            String ext = "test-jar".equals(type) ? "jar" : (JAR_PACKAGINGS.contains(type) ? "jar" : type);
            String cls = (classifier == null || classifier.isBlank())
                    ? ("test-jar".equals(type) ? "tests" : "")
                    : classifier;
            String fileName = cls.isEmpty()
                    ? artifactId + "-" + version + "." + ext
                    : artifactId + "-" + version + "-" + cls + "." + ext;
            return localRepo
                    .resolve(groupId.replace('.', '/'))
                    .resolve(artifactId)
                    .resolve(version)
                    .resolve(fileName);
        }

        private EffectivePom loadEffective(Path pomFile, int depth) {
            if (depth > 16) {
                throw new FallbackException("POM 父链过深: " + pomFile);
            }
            Path normalized = pomFile.toAbsolutePath().normalize();
            EffectivePom cached = effectiveCache.get(normalized);
            if (cached != null) {
                return cached;
            }
            List<RawPom> chain = new ArrayList<>();
            Path current = normalized;
            Set<Path> visited = new LinkedHashSet<>();
            while (current != null) {
                if (!visited.add(current)) {
                    throw new FallbackException("POM 继承循环: " + current);
                }
                RawPom raw = parseRaw(current);
                chain.add(raw);
                if (raw.parent == null) {
                    current = null;
                } else {
                    current = locateParent(current, raw);
                }
            }
            Collections.reverse(chain);

            Map<String, String> baseProps = new LinkedHashMap<>();
            String groupId = null;
            String artifactId = null;
            String version = null;
            String parentGroup = null;
            String parentArtifact = null;
            String parentVersion = null;

            for (RawPom raw : chain) {
                if (raw.parent != null) {
                    parentGroup = raw.parent.groupId;
                    parentArtifact = raw.parent.artifactId;
                    parentVersion = raw.parent.version;
                }
                if (raw.groupId != null) {
                    groupId = raw.groupId;
                } else if (groupId == null && parentGroup != null) {
                    groupId = parentGroup;
                }
                if (raw.artifactId != null) {
                    artifactId = raw.artifactId;
                }
                if (raw.version != null) {
                    version = raw.version;
                } else if (version == null && parentVersion != null) {
                    version = parentVersion;
                }
                baseProps.putAll(raw.properties);
            }
            Map<String, String> props = new LinkedHashMap<>(baseProps);
            if (groupId != null) props.put("project.groupId", groupId);
            if (artifactId != null) props.put("project.artifactId", artifactId);
            if (version != null) props.put("project.version", version);
            if (groupId != null) props.put("pom.groupId", groupId);
            if (artifactId != null) props.put("pom.artifactId", artifactId);
            if (version != null) props.put("pom.version", version);
            if (parentGroup != null) {
                props.put("project.parent.groupId", parentGroup);
                props.putIfAbsent("parent.groupId", parentGroup);
            }
            if (parentArtifact != null) {
                props.put("project.parent.artifactId", parentArtifact);
                props.putIfAbsent("parent.artifactId", parentArtifact);
            }
            if (parentVersion != null) {
                props.put("project.parent.version", parentVersion);
                props.putIfAbsent("parent.version", parentVersion);
            }
            Path leafDir = chain.get(chain.size() - 1).pomDir;
            if (leafDir != null) {
                String dirText = leafDir.toAbsolutePath().normalize().toString();
                props.put("basedir", dirText);
                props.put("project.basedir", dirText);
                props.put("project.build.directory", leafDir.resolve("target").toAbsolutePath().normalize().toString());
            }
            String envJavaHome = System.getenv("JAVA_HOME");
            if (envJavaHome != null && !envJavaHome.isBlank()) {
                Path jreDir = Path.of(envJavaHome, "jre");
                props.putIfAbsent("java.home", Files.isDirectory(jreDir)
                        ? jreDir.toAbsolutePath().normalize().toString()
                        : Path.of(envJavaHome).toAbsolutePath().normalize().toString());
            }
            props.putAll(cliProps);
            for (RawPom raw : chain) {
                for (RawProfile profile : raw.profiles) {
                    if (isProfileActive(profile, raw.profiles, props, raw.pomDir)) {
                        props.putAll(profile.properties);
                    }
                }
            }
            props.putAll(cliProps);

            groupId = resolveRequired(groupId, props, "groupId");
            artifactId = resolveRequired(artifactId, props, "artifactId");
            version = resolveRequired(version, props, "version");
            props.put("project.groupId", groupId);
            props.put("project.artifactId", artifactId);
            props.put("project.version", version);
            props.put("pom.groupId", groupId);
            props.put("pom.artifactId", artifactId);
            props.put("pom.version", version);
            props.putIfAbsent("groupId", groupId);
            props.putIfAbsent("artifactId", artifactId);
            props.putIfAbsent("version", version);

            Map<ManagedKey, ManagedDep> managed = new LinkedHashMap<>();
            List<RawDep> deferredImports = new ArrayList<>();
            for (int i = chain.size() - 1; i >= 0; i--) {
                RawPom raw = chain.get(i);
                List<RawDep> layerManaged = new ArrayList<>();
                for (RawProfile profile : raw.profiles) {
                    if (isProfileActive(profile, raw.profiles, props, raw.pomDir)) {
                        layerManaged.addAll(profile.managed);
                    }
                }
                layerManaged.addAll(raw.managed);
                for (RawDep dep : layerManaged) {
                    if (isBomImport(dep, props)) {
                        deferredImports.add(dep);
                    } else {
                        addDirectManaged(dep, props, managed);
                    }
                }
            }
            Set<String> bomStack = new LinkedHashSet<>();
            for (RawDep bomDep : deferredImports) {
                addBomImport(bomDep, props, managed, bomStack, depth);
            }

            Map<ManagedKey, ResolvedDecl> dedupedDeps = new LinkedHashMap<>();
            for (RawPom raw : chain) {
                List<RawDep> layerDeps = new ArrayList<>(raw.deps);
                for (RawProfile profile : raw.profiles) {
                    if (isProfileActive(profile, raw.profiles, props, raw.pomDir)) {
                        layerDeps.addAll(profile.deps);
                    }
                }
                for (RawDep dep : layerDeps) {
                    ResolvedDecl decl = resolveDecl(dep, props);
                    dedupedDeps.put(decl.managedKey(), decl);
                }
            }
            List<ResolvedDecl> deps = new ArrayList<>(dedupedDeps.size());
            // Re-resolve with selfManaged in case a POM omits version/scope/exclusions declared in its own/parent dependencyManagement
            for (ResolvedDecl decl : dedupedDeps.values()) {
                ManagedDep m = managed.get(decl.managedKey());
                if (m == null) {
                    deps.add(decl);
                } else {
                    String v = firstNonBlank(decl.version, m.version);
                    String s = firstNonBlank(decl.scope, m.scope);
                    Set<Exclusion> ex = new LinkedHashSet<>(decl.exclusions);
                    ex.addAll(m.exclusions);
                    deps.add(new ResolvedDecl(decl.groupId, decl.artifactId, v, s, decl.type, decl.classifier, decl.optional, decl.systemPath, ex));
                }
            }

            RawRelocation relocation = chain.get(chain.size() - 1).relocation;
            if (relocation != null) {
                relocation = new RawRelocation(
                        relocation.groupId == null ? null : resolveOptional(relocation.groupId, props),
                        relocation.artifactId == null ? null : resolveOptional(relocation.artifactId, props),
                        relocation.version == null ? null : resolveOptional(relocation.version, props)
                );
            }

            EffectivePom result = new EffectivePom(groupId, artifactId, version, managed, deps, relocation);
            effectiveCache.put(normalized, result);
            return result;
        }

        private static boolean isBomImport(RawDep raw, Map<String, String> props) {
            String s = interpolateNullable(raw.scope, props);
            String t = interpolateNullable(raw.type, props);
            if (t == null || t.isBlank()) t = "jar";
            return "import".equals(s) && "pom".equals(t);
        }

        private void addDirectManaged(RawDep raw, Map<String, String> props, Map<ManagedKey, ManagedDep> out) {
            String g = resolveRequired(raw.groupId, props, "managed.groupId");
            String a = resolveRequired(raw.artifactId, props, "managed.artifactId");
            String v = interpolateNullable(raw.version, props);
            String s = interpolateNullable(raw.scope, props);
            String t = interpolateNullable(raw.type, props);
            String c = interpolateNullable(raw.classifier, props);
            if (t == null || t.isBlank()) t = "jar";
            if (c == null) c = "";
            Set<Exclusion> exclusions = resolveExclusions(raw.exclusions, props);
            ManagedKey key = new ManagedKey(g, a, t, c);
            out.putIfAbsent(key, new ManagedDep(g, a, v, s, t, c, exclusions));
        }

        private void addBomImport(RawDep raw, Map<String, String> props, Map<ManagedKey, ManagedDep> out,
                                  Set<String> bomStack, int depth) {
            String g = resolveRequired(raw.groupId, props, "managed.groupId");
            String a = resolveRequired(raw.artifactId, props, "managed.artifactId");
            String v = interpolateNullable(raw.version, props);
            if (v == null || v.isBlank() || v.contains("${")) {
                throw new FallbackException("BOM 缺少或未消解版本: " + g + ":" + a + ":" + v);
            }
            checkVersionStatic(v);
            String bomId = g + ":" + a + ":" + v;
            if (!bomStack.add(bomId)) {
                return;
            }
            EffectivePom bom = loadEffective(repoPomOrFail(g, a, v), depth + 1);
            for (Map.Entry<ManagedKey, ManagedDep> entry : bom.managed.entrySet()) {
                out.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }

        private Path repoPomOrFail(String g, String a, String v) {
            Path p = repoPom(g, a, v);
            if (!Files.isRegularFile(p)) {
                throw new FallbackException("缺失本地 BOM: " + g + ":" + a + ":" + v);
            }
            return p;
        }

        private ResolvedDecl resolveDecl(RawDep raw, Map<String, String> props) {
            String g = resolveRequired(raw.groupId, props, "dep.groupId");
            String a = resolveRequired(raw.artifactId, props, "dep.artifactId");
            String v = interpolateNullable(raw.version, props);
            String s = interpolateNullable(raw.scope, props);
            String t = interpolateNullable(raw.type, props);
            String c = interpolateNullable(raw.classifier, props);
            String opt = interpolateNullable(raw.optional, props);
            String sysPath = interpolateNullable(raw.systemPath, props);
            if (t == null || t.isBlank()) t = "jar";
            if (c == null) c = "";
            boolean isOptional = "true".equalsIgnoreCase(opt);
            Set<Exclusion> exclusions = resolveExclusions(raw.exclusions, props);
            return new ResolvedDecl(g, a, v, s, t, c, isOptional, sysPath, exclusions);
        }

        private Set<Exclusion> resolveExclusions(List<Exclusion> rawList, Map<String, String> props) {
            if (rawList.isEmpty()) {
                return Collections.emptySet();
            }
            Set<Exclusion> out = new LinkedHashSet<>();
            for (Exclusion ex : rawList) {
                String g = resolveRequired(ex.groupId, props, "exclusion.groupId");
                String a = resolveRequired(ex.artifactId, props, "exclusion.artifactId");
                out.add(new Exclusion(g, a));
            }
            return out;
        }

        private Path locateParent(Path childPom, RawPom childRaw) {
            RawParent p = childRaw.parent;
            if (p.relativePath == null || !p.relativePath.isBlank()) {
                String rel = p.relativePath == null ? "../pom.xml" : p.relativePath;
                Path candidate = childRaw.pomDir.resolve(rel).normalize();
                if (Files.isDirectory(candidate)) {
                    candidate = candidate.resolve("pom.xml");
                }
                if (Files.isRegularFile(candidate)) {
                    RawPom parentRaw = parseRaw(candidate);
                    if (p.artifactId.equals(parentRaw.artifactId)) {
                        return candidate;
                    }
                }
            }
            Map<String, String> localProps = new LinkedHashMap<>(childRaw.properties);
            localProps.putAll(cliProps);
            String pg = resolveRequired(p.groupId, localProps, "parent.groupId");
            String pa = resolveRequired(p.artifactId, localProps, "parent.artifactId");
            String pv = resolveRequired(p.version, localProps, "parent.version");
            checkVersionStatic(pv);
            Path repoFile = repoPom(pg, pa, pv);
            if (!Files.isRegularFile(repoFile)) {
                throw new FallbackException("缺失本地父 POM: " + pg + ":" + pa + ":" + pv);
            }
            return repoFile;
        }

        private boolean isProfileActive(RawProfile profile, List<RawProfile> siblings,
                                        Map<String, String> props, Path pomDir) {
            if (profile.id != null && profiles.disabled.contains(profile.id)) {
                return false;
            }
            if (profile.id != null && profiles.enabled.contains(profile.id)) {
                return true;
            }
            if (matchesActivation(profile, props, pomDir)) {
                return true;
            }
            if (profile.activeByDefault && profiles.enabled.isEmpty()) {
                for (RawProfile other : siblings) {
                    if (other != profile && matchesActivation(other, props, pomDir)) {
                        return false;
                    }
                }
                return true;
            }
            return false;
        }

        private boolean matchesActivation(RawProfile profile, Map<String, String> props, Path pomDir) {
            if (!profile.hasConditionalActivation) {
                return false;
            }
            if (profile.activationPropName != null) {
                boolean negate = profile.activationPropName.startsWith("!");
                String key = negate ? profile.activationPropName.substring(1) : profile.activationPropName;
                String actual = cliProps.containsKey(key) ? cliProps.get(key) : props.get(key);
                if (negate) {
                    if (actual != null) return false;
                } else if (profile.activationPropValue != null) {
                    boolean valNegate = profile.activationPropValue.startsWith("!");
                    String expected = valNegate ? profile.activationPropValue.substring(1) : profile.activationPropValue;
                    if (valNegate) {
                        if (expected.equals(actual)) return false;
                    } else if (!expected.equals(actual)) {
                        return false;
                    }
                } else if (actual == null) {
                    return false;
                }
            }
            if (profile.activationFileExists != null) {
                String path = resolveRequired(profile.activationFileExists, props, "activation.file.exists");
                if (!Files.exists(pomDir.resolve(path))) return false;
            }
            if (profile.activationFileMissing != null) {
                String path = resolveRequired(profile.activationFileMissing, props, "activation.file.missing");
                if (Files.exists(pomDir.resolve(path))) return false;
            }
            if (profile.activationJdk != null && !matchesJdk(profile.activationJdk, effectiveJdk)) {
                return false;
            }
            if (profile.activationOs != null && !matchesOs(profile.activationOs)) {
                return false;
            }
            return true;
        }

        private static boolean matchesJdk(String specRaw, String currentJdk) {
            if (specRaw == null || specRaw.isBlank()) {
                return false;
            }
            String spec = specRaw.trim();
            boolean negate = spec.startsWith("!");
            if (negate) {
                spec = spec.substring(1).trim();
            }
            boolean matched;
            if (spec.startsWith("[") || spec.startsWith("(")) {
                matched = matchesVersionRange(spec, currentJdk);
            } else {
                matched = currentJdk.equals(spec) || currentJdk.startsWith(spec + ".");
            }
            return negate != matched;
        }

        private static boolean matchesVersionRange(String rangeSpec, String current) {
            int depth = 0;
            int start = 0;
            for (int i = 0; i < rangeSpec.length(); i++) {
                char c = rangeSpec.charAt(i);
                if (c == '[' || c == '(') {
                    depth++;
                } else if (c == ']' || c == ')') {
                    depth = Math.max(0, depth - 1);
                } else if (c == ',' && depth == 0) {
                    if (segmentMatches(rangeSpec.substring(start, i).trim(), current)) {
                        return true;
                    }
                    start = i + 1;
                }
            }
            return segmentMatches(rangeSpec.substring(start).trim(), current);
        }

        private static boolean segmentMatches(String seg, String current) {
            if (seg.length() < 3) {
                return false;
            }
            char leftBracket = seg.charAt(0);
            char rightBracket = seg.charAt(seg.length() - 1);
            boolean leftInc = leftBracket == '[';
            boolean rightInc = rightBracket == ']';
            String body = seg.substring(1, seg.length() - 1);
            int comma = body.indexOf(',');
            if (comma < 0) {
                return leftInc && rightInc && compareVersion(current, body.trim()) == 0;
            }
            String lower = body.substring(0, comma).trim();
            String upper = body.substring(comma + 1).trim();
            if (!lower.isEmpty()) {
                int cmp = compareVersion(current, lower);
                if (leftInc ? cmp < 0 : cmp <= 0) {
                    return false;
                }
            }
            if (!upper.isEmpty()) {
                int cmp = compareVersion(current, upper);
                if (rightInc ? cmp > 0 : cmp >= 0) {
                    return false;
                }
            }
            return true;
        }

        private static int compareVersion(String a, String b) {
            int[] va = parseVersionParts(a);
            int[] vb = parseVersionParts(b);
            int len = Math.max(va.length, vb.length);
            for (int i = 0; i < len; i++) {
                int x = i < va.length ? va[i] : 0;
                int y = i < vb.length ? vb[i] : 0;
                if (x != y) {
                    return Integer.compare(x, y);
                }
            }
            return 0;
        }

        private static int[] parseVersionParts(String raw) {
            String clean = raw == null ? "" : raw.trim().replaceAll("[^0-9._-]", "");
            String[] tokens = clean.split("[._-]");
            List<Integer> nums = new ArrayList<>(tokens.length);
            for (String t : tokens) {
                if (t.isEmpty()) continue;
                try {
                    nums.add(Integer.parseInt(t));
                } catch (NumberFormatException ignored) {
                    break;
                }
            }
            if (nums.size() >= 2 && nums.get(0) == 1 && nums.get(1) >= 5 && nums.get(1) <= 8) {
                // normalize 1.8 -> [1, 8, ...] vs 8 -> keep comparable by mapping 8 -> [1, 8]
            } else if (!nums.isEmpty() && nums.get(0) >= 5 && nums.get(0) <= 8) {
                nums.add(0, 1);
            }
            int[] arr = new int[nums.size()];
            for (int i = 0; i < nums.size(); i++) {
                arr[i] = nums.get(i);
            }
            return arr;
        }

        private static boolean matchesOs(RawOs os) {
            String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            String osArch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            String osVer = System.getProperty("os.version", "").toLowerCase(Locale.ROOT);
            if (os.name != null && !matchOsField(os.name, osName)) {
                return false;
            }
            if (os.arch != null && !matchOsField(os.arch, osArch)) {
                return false;
            }
            if (os.version != null && !matchOsField(os.version, osVer)) {
                return false;
            }
            if (os.family != null) {
                String fam = os.family.trim().toLowerCase(Locale.ROOT);
                boolean neg = fam.startsWith("!");
                if (neg) fam = fam.substring(1).trim();
                boolean hit = switch (fam) {
                    case "windows" -> osName.contains("win");
                    case "mac" -> osName.contains("mac");
                    case "unix" -> osName.contains("nix") || osName.contains("nux")
                            || osName.contains("aix") || osName.contains("mac") || osName.contains("freebsd");
                    case "dos" -> osName.contains("win") || osName.contains("dos");
                    default -> osName.contains(fam);
                };
                if (neg == hit) {
                    return false;
                }
            }
            return true;
        }

        private static boolean matchOsField(String expectedRaw, String actual) {
            String expected = expectedRaw.trim().toLowerCase(Locale.ROOT);
            boolean neg = expected.startsWith("!");
            if (neg) {
                expected = expected.substring(1).trim();
            }
            return neg != actual.equals(expected);
        }

        List<ResolvedArtifact> resolveModule(
                EffectivePom rootPom,
                ClasspathType targetScope,
                Map<String, ModuleDescriptor> reactorById,
                Map<String, EffectivePom> reactorPoms
        ) {
            Map<ManagedKey, ManagedDep> rootManaged = rootPom.managed;
            String selfKey = rootPom.groupId + ":" + rootPom.artifactId;
            Map<ManagedKey, SelectedNode> selected = new LinkedHashMap<>();
            Map<ManagedKey, ManagedKey> redirectedTo = new HashMap<>();
            Queue<DepNode> queue = new ArrayDeque<>();

            for (ResolvedDecl decl : rootPom.deps) {
                ManagedDep m = rootManaged.get(decl.managedKey());
                String version = firstNonBlank(decl.version, m == null ? null : m.version);
                String scope = firstNonBlank(decl.scope, m == null ? null : m.scope);
                if (scope == null || scope.isBlank()) {
                    scope = "compile";
                }
                if ("import".equals(scope)) {
                    continue;
                }
                if (version == null || version.isBlank()) {
                    throw new FallbackException("直接依赖缺少版本: " + decl.groupId + ":" + decl.artifactId);
                }
                checkVersionStatic(version);
                Set<Exclusion> exclusions = new LinkedHashSet<>(decl.exclusions);
                if (m != null) {
                    exclusions.addAll(m.exclusions);
                }
                queue.add(new DepNode(decl.groupId, decl.artifactId, version, decl.type, decl.classifier,
                        scope, decl.optional, decl.systemPath, 1, exclusions));
            }

            while (!queue.isEmpty()) {
                DepNode node = queue.poll();
                String identity = node.groupId + ":" + node.artifactId;
                if (identity.equals(selfKey)) {
                    continue;
                }
                ManagedKey key = new ManagedKey(node.groupId, node.artifactId, node.type, node.classifier);
                if (selected.containsKey(key)) {
                    continue;
                }

                String effectiveVersion = node.version;
                String effectiveScope = node.scope;
                EffectivePom depPom = null;
                boolean isReactor = reactorById.containsKey(identity);
                if (isReactor) {
                    depPom = reactorPoms.get(identity);
                } else if (!"system".equals(effectiveScope) && !"pom".equals(node.type)) {
                    depPom = loadRepoPom(node.groupId, node.artifactId, effectiveVersion);
                    if (depPom.relocation != null) {
                        String rg = firstNonBlank(depPom.relocation.groupId, node.groupId);
                        String ra = firstNonBlank(depPom.relocation.artifactId, node.artifactId);
                        String rv = firstNonBlank(depPom.relocation.version, effectiveVersion);
                        if (!isExcluded(rg, ra, node.exclusions)) {
                            ManagedKey relKey = new ManagedKey(rg, ra, node.type, node.classifier);
                            ManagedDep relManaged = rootManaged.get(relKey);
                            if (relManaged != null && relManaged.version != null && !relManaged.version.isBlank()) {
                                rv = relManaged.version;
                            }
                            checkVersionStatic(rv);
                            if (!selected.containsKey(relKey)) {
                                redirectedTo.put(key, relKey);
                                queue.add(new DepNode(rg, ra, rv, node.type, node.classifier,
                                        effectiveScope, node.optional, node.systemPath, node.depth, node.exclusions));
                            }
                        }
                        continue;
                    }
                }

                selected.put(key, new SelectedNode(node, isReactor, depPom));

                if (depPom == null || node.optional || "pom".equals(node.type)) {
                    continue;
                }
                if (node.depth >= 2 && !"compile".equals(effectiveScope) && !"runtime".equals(effectiveScope)) {
                    continue;
                }

                for (ResolvedDecl child : depPom.deps) {
                    if (child.optional || isExcluded(child.groupId, child.artifactId, node.exclusions)) {
                        continue;
                    }
                    String childDeclaredScope = child.scope == null || child.scope.isBlank() ? "compile" : child.scope;
                    if (!"compile".equals(childDeclaredScope) && !"runtime".equals(childDeclaredScope)
                            && !"system".equals(childDeclaredScope)) {
                        continue;
                    }
                    ManagedDep managed = rootManaged.get(child.managedKey());
                    String childVersion = managed != null && managed.version != null && !managed.version.isBlank()
                            ? managed.version
                            : child.version;
                    if (childVersion == null || childVersion.isBlank()) {
                        throw new FallbackException("传递依赖缺少版本: " + child.groupId + ":" + child.artifactId);
                    }
                    checkVersionStatic(childVersion);

                    String transitiveScope = "system".equals(childDeclaredScope)
                            ? "system"
                            : combineScope(effectiveScope, childDeclaredScope);
                    if (managed != null && managed.scope != null && !managed.scope.isBlank()) {
                        transitiveScope = managed.scope;
                    }
                    if (!scopeCanPassTransitive(transitiveScope, targetScope)) {
                        continue;
                    }

                    Set<Exclusion> childExclusions = new LinkedHashSet<>(node.exclusions);
                    childExclusions.addAll(child.exclusions);
                    if (managed != null) {
                        childExclusions.addAll(managed.exclusions);
                    }
                    queue.add(new DepNode(child.groupId, child.artifactId, childVersion,
                            child.type, child.classifier, transitiveScope, false, child.systemPath,
                            node.depth + 1, childExclusions));
                }
            }

            List<SelectedNode> ordered = orderDfs(rootPom, selected, redirectedTo);
            List<ResolvedArtifact> result = new ArrayList<>();
            for (SelectedNode item : ordered) {
                DepNode n = item.node;
                if ("pom".equals(n.type) || !scopeIncluded(n.scope, targetScope)) {
                    continue;
                }
                if ("system".equals(n.scope)) {
                    if (n.systemPath == null || n.systemPath.isBlank() || n.systemPath.contains("${")) {
                        throw new FallbackException("无法解析 systemPath: " + n.groupId + ":" + n.artifactId);
                    }
                    Path sysJar = Path.of(n.systemPath).toAbsolutePath().normalize();
                    if (!Files.isRegularFile(sysJar)) {
                        throw new FallbackException("缺失 systemPath JAR: " + sysJar);
                    }
                    result.add(new ResolvedArtifact(
                            n.groupId, n.artifactId, n.version, n.classifier, n.type, n.scope, sysJar, false
                    ));
                    continue;
                }
                if (item.reactor) {
                    ModuleDescriptor reactorMod = reactorById.get(n.groupId + ":" + n.artifactId);
                    Path jarPath = reactorMod != null
                            ? reactorMod.baseDir().resolve("target").resolve(n.artifactId + "-" + n.version + ".jar")
                            : repoArtifact(n.groupId, n.artifactId, n.version, n.type, n.classifier);
                    result.add(new ResolvedArtifact(
                            n.groupId, n.artifactId, n.version, n.classifier, n.type, n.scope,
                            jarPath.toAbsolutePath().normalize(), true
                    ));
                } else {
                    Path jarPath = repoArtifact(n.groupId, n.artifactId, n.version, n.type, n.classifier);
                    if (!Files.isRegularFile(jarPath)) {
                        throw new FallbackException("缺失本地 JAR: " + jarPath);
                    }
                    result.add(new ResolvedArtifact(
                            n.groupId, n.artifactId, n.version, n.classifier, n.type, n.scope,
                            jarPath.toAbsolutePath().normalize(), false
                    ));
                }
            }
            return result;
        }

        private static List<SelectedNode> orderDfs(EffectivePom rootPom, Map<ManagedKey, SelectedNode> selected,
                                                   Map<ManagedKey, ManagedKey> redirectedTo) {
            List<SelectedNode> out = new ArrayList<>(selected.size());
            Set<ManagedKey> visited = new LinkedHashSet<>();
            for (ResolvedDecl decl : rootPom.deps) {
                visitDfs(decl.managedKey(), selected, redirectedTo, visited, out);
            }
            for (Map.Entry<ManagedKey, SelectedNode> entry : selected.entrySet()) {
                if (visited.add(entry.getKey())) {
                    out.add(entry.getValue());
                }
            }
            return out;
        }

        private static void visitDfs(ManagedKey rawKey, Map<ManagedKey, SelectedNode> selected,
                                     Map<ManagedKey, ManagedKey> redirectedTo,
                                     Set<ManagedKey> visited, List<SelectedNode> out) {
            ManagedKey key = rawKey;
            for (int hop = 0; hop < 4 && !selected.containsKey(key) && redirectedTo.containsKey(key); hop++) {
                key = redirectedTo.get(key);
            }
            SelectedNode item = selected.get(key);
            if (item == null || !visited.add(key)) {
                return;
            }
            out.add(item);
            if (item.depPom != null && !item.node.optional) {
                for (ResolvedDecl child : item.depPom.deps) {
                    if (child.optional || isExcluded(child.groupId, child.artifactId, item.node.exclusions)) {
                        continue;
                    }
                    String cs = child.scope == null || child.scope.isBlank() ? "compile" : child.scope;
                    if (!"compile".equals(cs) && !"runtime".equals(cs) && !"system".equals(cs)) {
                        continue;
                    }
                    visitDfs(child.managedKey(), selected, redirectedTo, visited, out);
                }
            }
        }

        private static boolean scopeCanPassTransitive(String scope, ClasspathType targetScope) {
            if ("import".equals(scope)) {
                return false;
            }
            if ("system".equals(scope)) {
                return targetScope == ClasspathType.COMPILE || targetScope == ClasspathType.TEST;
            }
            if (targetScope == ClasspathType.COMPILE) {
                return "compile".equals(scope) || "provided".equals(scope);
            }
            if (targetScope == ClasspathType.RUNTIME) {
                return "compile".equals(scope) || "runtime".equals(scope);
            }
            return true;
        }

        private static String combineScope(String parentScope, String childScope) {
            if ("provided".equals(parentScope)) {
                return "provided";
            }
            if ("test".equals(parentScope)) {
                return "test";
            }
            if ("runtime".equals(parentScope)) {
                return "runtime";
            }
            return "runtime".equals(childScope) ? "runtime" : "compile";
        }

        private static boolean scopeIncluded(String artifactScope, ClasspathType scope) {
            return switch (scope) {
                case COMPILE -> "compile".equals(artifactScope) || "provided".equals(artifactScope) || "system".equals(artifactScope);
                case RUNTIME -> "compile".equals(artifactScope) || "runtime".equals(artifactScope);
                case TEST -> !"import".equals(artifactScope);
            };
        }

        private static boolean isExcluded(String g, String a, Set<Exclusion> exclusions) {
            for (Exclusion ex : exclusions) {
                boolean gMatch = "*".equals(ex.groupId) || ex.groupId.equals(g);
                boolean aMatch = "*".equals(ex.artifactId) || ex.artifactId.equals(a);
                if (gMatch && aMatch) {
                    return true;
                }
            }
            return false;
        }

        private static void checkVersionStatic(String version) {
            if (version == null || version.isBlank()) {
                return;
            }
            if (version.contains("${")) {
                throw new FallbackException("未消解占位符版本: " + version);
            }
            if (version.contains("[") || version.contains("]") || version.contains("(") || version.contains(")")
                    || "LATEST".equals(version) || "RELEASE".equals(version)) {
                throw new FallbackException("动态或区间版本: " + version);
            }
        }

        private static String interpolateNullable(String raw, Map<String, String> props) {
            return raw == null ? null : interpolate(raw, props);
        }

        private static String resolveRequired(String raw, Map<String, String> props, String field) {
            if (raw == null) {
                throw new FallbackException("缺少字段: " + field);
            }
            String val = interpolate(raw, props);
            if (val.contains("${")) {
                throw new FallbackException("未消解占位符 (" + field + "): " + val);
            }
            return val;
        }

        private static String resolveOptional(String raw, Map<String, String> props) {
            if (raw == null) {
                return null;
            }
            String val = interpolate(raw, props);
            if (val.contains("${")) {
                throw new FallbackException("未消解占位符: " + val);
            }
            return val;
        }

        private static String interpolate(String raw, Map<String, String> props) {
            String cur = raw.trim();
            for (int round = 0; round < 10 && cur.contains("${"); round++) {
                Matcher m = PLACEHOLDER.matcher(cur);
                StringBuilder sb = new StringBuilder();
                boolean changed = false;
                while (m.find()) {
                    String key = m.group(1).trim();
                    String val = props.get(key);
                    if (val == null && key.startsWith("env.")) {
                        val = System.getenv(key.substring(4));
                    }
                    if (val == null && !key.startsWith("project.") && !key.startsWith("pom.") && !key.startsWith("env.")) {
                        val = "user.home".equals(key) ? io.jdep.config.JdepPaths.userHome() : System.getProperty(key);
                    }
                    if (val != null) {
                        m.appendReplacement(sb, Matcher.quoteReplacement(val));
                        changed = true;
                    } else {
                        m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    }
                }
                m.appendTail(sb);
                cur = sb.toString();
                if (!changed) {
                    break;
                }
            }
            return cur;
        }

        private RawPom parseRaw(Path pomFile) {
            RawPom cached = rawCache.get(pomFile);
            if (cached != null) {
                return cached;
            }
            Element root = Xmls.parse(pomFile).getDocumentElement();
            Element parentEl = Xmls.child(root, "parent");
            RawParent parent = null;
            if (parentEl != null) {
                parent = new RawParent(
                        Xmls.text(parentEl, "groupId"),
                        Xmls.text(parentEl, "artifactId"),
                        Xmls.text(parentEl, "version"),
                        Xmls.text(parentEl, "relativePath")
                );
            }
            String g = Xmls.text(root, "groupId");
            String a = Xmls.text(root, "artifactId");
            String v = Xmls.text(root, "version");

            Map<String, String> properties = readProps(Xmls.child(root, "properties"));
            List<RawDep> managed = readManaged(Xmls.child(root, "dependencyManagement"));
            List<RawDep> deps = readDeps(Xmls.child(root, "dependencies"));
            List<RawProfile> profilesList = readProfiles(Xmls.child(root, "profiles"));
            RawRelocation relocation = readRelocation(Xmls.child(root, "distributionManagement"));

            RawPom parsed = new RawPom(pomFile.getParent(), parent, g, a, v, properties, managed, deps, profilesList, relocation);
            rawCache.put(pomFile, parsed);
            return parsed;
        }

        private static Map<String, String> readProps(Element propsEl) {
            Map<String, String> map = new LinkedHashMap<>();
            if (propsEl == null) {
                return map;
            }
            var children = propsEl.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node node = children.item(i);
                if (node instanceof Element el) {
                    String text = el.getTextContent();
                    if (text != null) {
                        map.put(el.getTagName(), text.trim());
                    }
                }
            }
            return map;
        }

        private static List<RawDep> readManaged(Element dmEl) {
            if (dmEl == null) {
                return List.of();
            }
            return readDeps(Xmls.child(dmEl, "dependencies"));
        }

        private static List<RawDep> readDeps(Element depsEl) {
            if (depsEl == null) {
                return List.of();
            }
            List<RawDep> list = new ArrayList<>();
            for (Element dep : Xmls.children(depsEl, "dependency")) {
                List<Exclusion> exclusions = new ArrayList<>();
                Element exclParent = Xmls.child(dep, "exclusions");
                for (Element ex : Xmls.children(exclParent, "exclusion")) {
                    String eg = Xmls.text(ex, "groupId");
                    String ea = Xmls.text(ex, "artifactId");
                    if (eg != null && ea != null) {
                        exclusions.add(new Exclusion(eg, ea));
                    }
                }
                list.add(new RawDep(
                        Xmls.text(dep, "groupId"),
                        Xmls.text(dep, "artifactId"),
                        Xmls.text(dep, "version"),
                        Xmls.text(dep, "scope"),
                        Xmls.text(dep, "type"),
                        Xmls.text(dep, "classifier"),
                        Xmls.text(dep, "optional"),
                        Xmls.text(dep, "systemPath"),
                        exclusions
                ));
            }
            return list;
        }

        private static List<RawProfile> readProfiles(Element profilesEl) {
            if (profilesEl == null) {
                return List.of();
            }
            List<RawProfile> list = new ArrayList<>();
            for (Element profile : Xmls.children(profilesEl, "profile")) {
                String id = Xmls.text(profile, "id");
                Element activation = Xmls.child(profile, "activation");
                boolean activeByDefault = activation != null && "true".equalsIgnoreCase(Xmls.text(activation, "activeByDefault"));
                Element propEl = Xmls.child(activation, "property");
                String propName = Xmls.text(propEl, "name");
                String propValue = Xmls.text(propEl, "value");
                Element fileEl = Xmls.child(activation, "file");
                String fileExists = Xmls.text(fileEl, "exists");
                String fileMissing = Xmls.text(fileEl, "missing");
                String jdk = Xmls.text(activation, "jdk");
                Element osEl = Xmls.child(activation, "os");
                RawOs os = osEl == null ? null : new RawOs(
                        Xmls.text(osEl, "name"),
                        Xmls.text(osEl, "family"),
                        Xmls.text(osEl, "arch"),
                        Xmls.text(osEl, "version")
                );
                boolean hasCond = propName != null || fileExists != null || fileMissing != null || jdk != null || os != null;

                list.add(new RawProfile(
                        id,
                        activeByDefault,
                        hasCond,
                        propName,
                        propValue,
                        fileExists,
                        fileMissing,
                        jdk,
                        os,
                        readProps(Xmls.child(profile, "properties")),
                        readManaged(Xmls.child(profile, "dependencyManagement")),
                        readDeps(Xmls.child(profile, "dependencies"))
                ));
            }
            return list;
        }

        private static RawRelocation readRelocation(Element dmEl) {
            Element rel = Xmls.child(dmEl, "relocation");
            if (rel == null) {
                return null;
            }
            return new RawRelocation(
                    Xmls.text(rel, "groupId"),
                    Xmls.text(rel, "artifactId"),
                    Xmls.text(rel, "version")
            );
        }

        private static String firstNonBlank(String a, String b) {
            return (a != null && !a.isBlank()) ? a : b;
        }
    }

    private record ProfileSpec(Set<String> enabled, Set<String> disabled) {
        static ProfileSpec of(List<String> profiles) {
            Set<String> enabled = new LinkedHashSet<>();
            Set<String> disabled = new LinkedHashSet<>();
            for (String item : profiles) {
                if (item == null || item.isBlank()) continue;
                String t = item.trim();
                if (t.startsWith("!") || t.startsWith("-")) {
                    disabled.add(t.substring(1).trim());
                } else if (t.startsWith("+")) {
                    enabled.add(t.substring(1).trim());
                } else {
                    enabled.add(t);
                }
            }
            return new ProfileSpec(enabled, disabled);
        }
    }

    private record RawParent(String groupId, String artifactId, String version, String relativePath) {
    }

    private record Exclusion(String groupId, String artifactId) {
    }

    private record RawDep(String groupId, String artifactId, String version, String scope,
                          String type, String classifier, String optional, String systemPath,
                          List<Exclusion> exclusions) {
    }

    private record RawOs(String name, String family, String arch, String version) {
    }

    private record RawProfile(String id, boolean activeByDefault, boolean hasConditionalActivation,
                              String activationPropName, String activationPropValue,
                              String activationFileExists, String activationFileMissing,
                              String activationJdk, RawOs activationOs,
                              Map<String, String> properties, List<RawDep> managed, List<RawDep> deps) {
    }

    private record RawRelocation(String groupId, String artifactId, String version) {
    }

    private record RawPom(Path pomDir, RawParent parent, String groupId, String artifactId, String version,
                          Map<String, String> properties, List<RawDep> managed, List<RawDep> deps,
                          List<RawProfile> profiles, RawRelocation relocation) {
    }

    private record ManagedKey(String groupId, String artifactId, String type, String classifier) {
    }

    private record ManagedDep(String groupId, String artifactId, String version, String scope,
                              String type, String classifier, Set<Exclusion> exclusions) {
    }

    private record ResolvedDecl(String groupId, String artifactId, String version, String scope,
                                String type, String classifier, boolean optional, String systemPath,
                                Set<Exclusion> exclusions) {
        ManagedKey managedKey() {
            return new ManagedKey(groupId, artifactId, type, classifier);
        }
    }

    private record EffectivePom(String groupId, String artifactId, String version,
                                Map<ManagedKey, ManagedDep> managed, List<ResolvedDecl> deps,
                                RawRelocation relocation) {
    }

    private record DepNode(String groupId, String artifactId, String version, String type, String classifier,
                           String scope, boolean optional, String systemPath, int depth, Set<Exclusion> exclusions) {
    }

    private record SelectedNode(DepNode node, boolean reactor, EffectivePom depPom) {
    }
}

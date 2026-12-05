package com.tencent.supersonic.common.prompt;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Central registry for all managed prompt templates.
 *
 * <p>Works both as a Spring-managed bean (configured via {@link PromptProperties}) and via
 * {@link #getInstance()} fallback for SPI-instantiated components and plain JUnit tests.
 */
@Slf4j
public class PromptRegistry {

    public static final String DEFAULT_PROFILE = "default";
    private static final String DEFAULT_CLASSPATH_PATTERN = "classpath*:prompts/default/**/*.md";
    private static final String PROFILE_CLASSPATH_PATTERN = "classpath*:prompts/profiles/*/**/*.md";

    private static volatile PromptRegistry activeInstance;

    private final PromptProperties properties;
    private final PathMatchingResourcePatternResolver resourceResolver;
    private final AtomicReference<PromptSnapshot> snapshotRef = new AtomicReference<>();
    private final Object reloadLock = new Object();
    private volatile String lastExternalDirSignature = "";
    private ScheduledExecutorService hotReloadExecutor;

    public PromptRegistry() {
        this(new PromptProperties());
    }

    public PromptRegistry(PromptProperties properties) {
        this.properties = properties == null ? new PromptProperties() : properties;
        this.resourceResolver = new PathMatchingResourcePatternResolver();
        PromptReloadResult init = reloadInternal(true);
        if (!init.isSuccess()) {
            throw new IllegalStateException(
                    "Failed to initialize PromptRegistry: " + String.join("; ", init.getErrors()));
        }
        startHotReloadWatcherIfNeeded();
    }

    public static PromptRegistry getInstance() {
        PromptRegistry current = activeInstance;
        if (current != null) {
            return current;
        }
        synchronized (PromptRegistry.class) {
            if (activeInstance == null) {
                activeInstance = new PromptRegistry();
            }
            return activeInstance;
        }
    }

    public static void setActiveInstance(PromptRegistry registry) {
        activeInstance = registry;
    }

    public PromptProperties getProperties() {
        return properties;
    }

    public String getDefaultProfile() {
        return StringUtils.defaultIfBlank(properties.getProfile(), DEFAULT_PROFILE).trim();
    }

    public String getActiveProfile() {
        return resolveEffectiveProfile(null);
    }

    public boolean isDebugOverrideEnabled() {
        return properties.getDebugOverride() != null && properties.getDebugOverride().isEnabled();
    }

    public PromptSnapshot getSnapshot() {
        return snapshotRef.get();
    }

    public Optional<PromptDefinition> find(String promptId) {
        return find(promptId, null);
    }

    public Optional<PromptDefinition> find(String promptId, String requestedProfile) {
        String effectiveProfile = resolveEffectiveProfile(requestedProfile);
        if (isDebugOverrideEnabled()) {
            String requestOverride = PromptOverrideContext.getTemplateOverride(promptId);
            if (StringUtils.isNotBlank(requestOverride)) {
                Optional<PromptDefinition> base = getSnapshot().resolve(promptId, effectiveProfile);
                PromptDefinition.PromptDefinitionBuilder builder = base
                        .map(PromptDefinition::toBuilder)
                        .orElseGet(() -> PromptDefinition.builder().id(promptId));
                return Optional.of(builder
                        .profile(effectiveProfile)
                        .template(requestOverride)
                        .source(PromptSource.REQUEST_OVERRIDE)
                        .location("request-override:" + promptId)
                        .contentHash(PromptMarkdownParser.shortSha256(requestOverride))
                        .build());
            }
        }
        return getSnapshot().resolve(promptId, effectiveProfile);
    }

    public PromptDefinition get(String promptId) {
        return get(promptId, null);
    }

    public PromptDefinition get(String promptId, String requestedProfile) {
        return find(promptId, requestedProfile).orElseThrow(() -> new IllegalArgumentException(
                "Prompt not found: " + promptId + " (profile="
                        + resolveEffectiveProfile(requestedProfile) + ")"));
    }

    public String getTemplate(String promptId) {
        return get(promptId, null).getTemplate();
    }

    public String getTemplate(String promptId, String requestedProfile) {
        return get(promptId, requestedProfile).getTemplate();
    }

    public RenderedPrompt render(String promptId, Map<String, ?> variables) {
        return render(promptId, null, null, variables);
    }

    public RenderedPrompt render(String promptId, String requestedProfile,
            Map<String, ?> variables) {
        return render(promptId, requestedProfile, null, variables);
    }

    /**
     * Renders a prompt, honoring (1) debug request override when enabled, (2) explicit custom
     * template override (e.g., Agent DB custom prompt) when non-blank and different from the
     * managed system template, or (3) the resolved managed {@link PromptDefinition}.
     */
    public RenderedPrompt render(String promptId, String requestedProfile,
            String customTemplateOverride, Map<String, ?> variables) {
        String effectiveProfile = resolveEffectiveProfile(requestedProfile);
        if (isDebugOverrideEnabled()) {
            String reqOverride = PromptOverrideContext.getTemplateOverride(promptId);
            if (StringUtils.isNotBlank(reqOverride)) {
                Set<String> literals = getSnapshot().resolve(promptId, effectiveProfile)
                        .map(def -> (Set<String>) new LinkedHashSet<>(def.getLiteralPlaceholders()))
                        .orElse(Collections.emptySet());
                return PromptRenderer.renderCustom(promptId, effectiveProfile,
                        PromptSource.REQUEST_OVERRIDE, reqOverride, variables, literals);
            }
        }
        Optional<PromptDefinition> managed = getSnapshot().resolve(promptId, effectiveProfile);
        if (StringUtils.isNotBlank(customTemplateOverride)) {
            if (managed.isPresent()
                    && StringUtils.equals(customTemplateOverride, managed.get().getTemplate())) {
                return PromptRenderer.render(managed.get(), variables);
            }
            // If an existing Agent stores an unmodified verbatim copy of the built-in default
            // template from before Phase 4, treat it as "follow system template" so switching
            // promptProfile (e.g. zh-cn / en-us / auto) or applying external overrides works seamlessly.
            PromptDefinition builtinDefault = getSnapshot().getBuiltinDefaults().get(promptId);
            if (managed.isPresent() && builtinDefault != null
                    && StringUtils.equals(customTemplateOverride, builtinDefault.getTemplate())) {
                return PromptRenderer.render(managed.get(), variables);
            }
            Set<String> literals = managed
                    .map(def -> (Set<String>) new LinkedHashSet<>(def.getLiteralPlaceholders()))
                    .orElse(Collections.emptySet());
            return PromptRenderer.renderCustom(promptId, effectiveProfile, PromptSource.AGENT_DB,
                    customTemplateOverride, variables, literals);
        }
        PromptDefinition definition = managed.orElseThrow(() -> new IllegalArgumentException(
                "Prompt not found: " + promptId + " (profile=" + effectiveProfile + ")"));
        return PromptRenderer.render(definition, variables);
    }

    public List<PromptDefinition> listCatalog(String requestedProfile) {
        String effectiveProfile = resolveEffectiveProfile(requestedProfile);
        return new ArrayList<>(getSnapshot().resolveAll(effectiveProfile).values());
    }

    /**
     * Resolves an accompanying resource file (e.g., {@code s2-exemplar.json}) with profile-aware
     * sparse fallback:
     * <ol>
     *   <li>{@code {externalDir}/exemplars/{stem}.{profile}.{ext}} (when profile != default)</li>
     *   <li>{@code {externalDir}/exemplars/{baseFileName}}</li>
     *   <li>{@code classpath:{stem}.{profile}.{ext}} (when profile != default)</li>
     *   <li>{@code classpath:{baseFileName}}</li>
     * </ol>
     */
    public Resource resolveProfiledResource(String baseFileName) {
        return resolveProfiledResource(baseFileName, null);
    }

    public Resource resolveProfiledResource(String baseFileName, String requestedProfile) {
        String effectiveProfile = resolveEffectiveProfile(requestedProfile);
        String profiledName = toProfiledFileName(baseFileName, effectiveProfile);
        boolean hasCustomProfile = !DEFAULT_PROFILE.equals(effectiveProfile);

        if (StringUtils.isNotBlank(properties.getExternalDir())) {
            Path root = Paths.get(properties.getExternalDir()).toAbsolutePath().normalize();
            Path exemplarsDir = root.resolve("exemplars");
            if (Files.isDirectory(exemplarsDir)) {
                if (hasCustomProfile) {
                    Resource extProfiled = safeExternalFile(root, exemplarsDir.resolve(profiledName));
                    if (extProfiled != null) {
                        return extProfiled;
                    }
                }
                Resource extDefault = safeExternalFile(root, exemplarsDir.resolve(baseFileName));
                if (extDefault != null) {
                    return extDefault;
                }
            }
        }
        if (hasCustomProfile) {
            ClassPathResource cpProfiled = new ClassPathResource(profiledName);
            if (cpProfiled.exists()) {
                return cpProfiled;
            }
        }
        return new ClassPathResource(baseFileName);
    }

    private Resource safeExternalFile(Path root, Path candidate) {
        try {
            if (!Files.isRegularFile(candidate)) {
                return null;
            }
            Path realRoot = root.toRealPath();
            Path realCandidate = candidate.toRealPath();
            if (!realCandidate.startsWith(realRoot)) {
                return null;
            }
            return new FileSystemResource(realCandidate);
        } catch (IOException e) {
            return null;
        }
    }

    static String toProfiledFileName(String baseFileName, String profile) {
        if (StringUtils.isBlank(baseFileName) || StringUtils.isBlank(profile)
                || DEFAULT_PROFILE.equals(profile)) {
            return baseFileName;
        }
        int dot = baseFileName.lastIndexOf('.');
        if (dot <= 0) {
            return baseFileName + "." + profile;
        }
        return baseFileName.substring(0, dot) + "." + profile + baseFileName.substring(dot);
    }

    public PromptReloadResult reload() {
        return reloadInternal(false);
    }

    private PromptReloadResult reloadInternal(boolean initialLoad) {
        synchronized (reloadLock) {
            List<String> errors = new ArrayList<>();
            Map<String, PromptDefinition> builtinDefaults = new LinkedHashMap<>();
            Map<String, Map<String, PromptDefinition>> builtinProfiles = new LinkedHashMap<>();
            Map<String, PromptDefinition> externalDefaults = new LinkedHashMap<>();
            Map<String, Map<String, PromptDefinition>> externalProfiles = new LinkedHashMap<>();

            loadClasspathDefaults(builtinDefaults, errors);
            loadClasspathProfiles(builtinProfiles, errors);
            loadExternalPrompts(externalDefaults, externalProfiles, errors);

            validateAll(builtinDefaults, builtinProfiles, externalDefaults, externalProfiles,
                    errors);

            Instant now = Instant.now();
            if (!errors.isEmpty()) {
                log.error("PromptRegistry reload rejected due to {} validation error(s): {}",
                        errors.size(), errors);
                PromptSnapshot current = snapshotRef.get();
                return PromptReloadResult.builder()
                        .success(false)
                        .reloadedAt(now)
                        .totalTemplates(current == null ? 0 : current.allPromptIds().size())
                        .availableProfiles(current == null ? Collections.emptyList()
                                : new ArrayList<>(current.getAvailableProfiles()))
                        .errors(errors)
                        .build();
            }

            PromptSnapshot oldSnapshot = snapshotRef.get();
            PromptSnapshot newSnapshot = new PromptSnapshot(builtinDefaults, builtinProfiles,
                    externalDefaults, externalProfiles, now);
            snapshotRef.set(newSnapshot);
            this.lastExternalDirSignature = computeExternalDirSignature();

            List<String> changedIds = computeChangedIds(oldSnapshot, newSnapshot);
            if (!initialLoad) {
                log.info("PromptRegistry reloaded successfully: total={}, profiles={}, changed={}",
                        newSnapshot.allPromptIds().size(), newSnapshot.getAvailableProfiles(),
                        changedIds);
            } else {
                log.info("PromptRegistry initialized: total={}, defaultProfile={}, profiles={}, externalDir='{}'",
                        newSnapshot.allPromptIds().size(), getDefaultProfile(),
                        newSnapshot.getAvailableProfiles(),
                        StringUtils.defaultString(properties.getExternalDir()));
            }
            return PromptReloadResult.builder()
                    .success(true)
                    .reloadedAt(now)
                    .totalTemplates(newSnapshot.allPromptIds().size())
                    .availableProfiles(new ArrayList<>(newSnapshot.getAvailableProfiles()))
                    .changedIds(changedIds)
                    .build();
        }
    }

    private String resolveEffectiveProfile(String requestedProfile) {
        if (StringUtils.isNotBlank(requestedProfile)
                && !PromptScopeContext.AUTO_PROFILE.equalsIgnoreCase(requestedProfile.trim())) {
            return requestedProfile.trim();
        }
        if (isDebugOverrideEnabled()) {
            String ctxProfile = PromptOverrideContext.getProfile();
            if (StringUtils.isNotBlank(ctxProfile)) {
                return ctxProfile;
            }
        }
        String scopedProfile = PromptScopeContext.getProfile();
        if (StringUtils.isNotBlank(scopedProfile)) {
            return scopedProfile;
        }
        return getDefaultProfile();
    }

    private void loadClasspathDefaults(Map<String, PromptDefinition> target, List<String> errors) {
        try {
            Resource[] resources = resourceResolver.getResources(DEFAULT_CLASSPATH_PATTERN);
            for (Resource resource : resources) {
                if (!resource.isReadable()) {
                    continue;
                }
                String url = resource.getURL().toString();
                String relPath = extractAfterMarker(url, "/prompts/default/");
                String raw = readResourceUtf8(resource);
                try {
                    PromptDefinition def = PromptMarkdownParser.parse(raw,
                            PromptSource.BUILTIN_DEFAULT, "default/" + relPath, DEFAULT_PROFILE);
                    putChecked(target, def, errors);
                } catch (Exception e) {
                    errors.add(e.getMessage());
                }
            }
        } catch (IOException e) {
            errors.add("Failed to scan classpath default prompts: " + e.getMessage());
        }
    }

    private void loadClasspathProfiles(Map<String, Map<String, PromptDefinition>> target,
            List<String> errors) {
        try {
            Resource[] resources = resourceResolver.getResources(PROFILE_CLASSPATH_PATTERN);
            for (Resource resource : resources) {
                if (!resource.isReadable()) {
                    continue;
                }
                String url = resource.getURL().toString();
                String afterProfiles = extractAfterMarker(url, "/prompts/profiles/");
                int slash = afterProfiles.indexOf('/');
                if (slash <= 0 || slash == afterProfiles.length() - 1) {
                    continue;
                }
                String profileName = afterProfiles.substring(0, slash);
                String relPath = afterProfiles.substring(slash + 1);
                String raw = readResourceUtf8(resource);
                try {
                    PromptDefinition def = PromptMarkdownParser.parse(raw,
                            PromptSource.BUILTIN_PROFILE,
                            "profiles/" + profileName + "/" + relPath, profileName);
                    putChecked(target.computeIfAbsent(profileName, k -> new LinkedHashMap<>()),
                            def, errors);
                } catch (Exception e) {
                    errors.add(e.getMessage());
                }
            }
        } catch (IOException e) {
            // Optional profiles directory may not exist
            log.debug("No classpath profile prompts found: {}", e.getMessage());
        }
    }

    private void loadExternalPrompts(Map<String, PromptDefinition> extDefaults,
            Map<String, Map<String, PromptDefinition>> extProfiles, List<String> errors) {
        if (StringUtils.isBlank(properties.getExternalDir())) {
            return;
        }
        Path root = Paths.get(properties.getExternalDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            log.debug("Configured external prompt directory does not exist yet: {}", root);
            return;
        }
        Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException e) {
            errors.add("Cannot resolve external prompt directory '" + root + "': " + e.getMessage());
            return;
        }

        Path defaultDir = root.resolve("default");
        if (Files.isDirectory(defaultDir)) {
            scanExternalTree(realRoot, defaultDir, DEFAULT_PROFILE, PromptSource.EXTERNAL_DEFAULT,
                    extDefaults, errors);
        }

        Path profilesDir = root.resolve("profiles");
        if (Files.isDirectory(profilesDir)) {
            try (Stream<Path> profileDirs = Files.list(profilesDir)) {
                profileDirs.filter(Files::isDirectory).sorted().forEach(profileDir -> {
                    String profileName = profileDir.getFileName().toString();
                    Map<String, PromptDefinition> map =
                            extProfiles.computeIfAbsent(profileName, k -> new LinkedHashMap<>());
                    scanExternalTree(realRoot, profileDir, profileName,
                            PromptSource.EXTERNAL_PROFILE, map, errors);
                });
            } catch (IOException e) {
                errors.add("Failed to list external profiles dir '" + profilesDir + "': "
                        + e.getMessage());
            }
        }
    }

    private void scanExternalTree(Path realRoot, Path dir, String profileName, PromptSource source,
            Map<String, PromptDefinition> target, List<String> errors) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .forEach(file -> {
                        try {
                            Path realFile = file.toRealPath();
                            if (!realFile.startsWith(realRoot)) {
                                errors.add("Blocked external prompt outside root directory: " + file);
                                return;
                            }
                            String relPath = realRoot.relativize(realFile).toString()
                                    .replace('\\', '/');
                            String raw = Files.readString(realFile, StandardCharsets.UTF_8);
                            PromptDefinition def = PromptMarkdownParser.parse(raw, source,
                                    "external:" + relPath, profileName);
                            putChecked(target, def, errors);
                        } catch (Exception e) {
                            errors.add("Failed to load external prompt '" + file + "': "
                                    + e.getMessage());
                        }
                    });
        } catch (IOException e) {
            errors.add("Failed to walk external prompt dir '" + dir + "': " + e.getMessage());
        }
    }

    private void validateAll(
            Map<String, PromptDefinition> builtinDefaults,
            Map<String, Map<String, PromptDefinition>> builtinProfiles,
            Map<String, PromptDefinition> externalDefaults,
            Map<String, Map<String, PromptDefinition>> externalProfiles,
            List<String> errors) {
        for (PromptDefinition def : builtinDefaults.values()) {
            errors.addAll(PromptContractValidator.validateDefinition(def));
        }
        for (PromptDefinition def : externalDefaults.values()) {
            errors.addAll(PromptContractValidator.validateDefinition(def));
            PromptDefinition base = builtinDefaults.get(def.getId());
            if (base != null) {
                errors.addAll(PromptContractValidator.validateProfileCompatibility(base, def));
            }
        }
        validateProfileMap(builtinDefaults, externalDefaults, builtinProfiles, errors);
        validateProfileMap(builtinDefaults, externalDefaults, externalProfiles, errors);
    }

    private void validateProfileMap(
            Map<String, PromptDefinition> builtinDefaults,
            Map<String, PromptDefinition> externalDefaults,
            Map<String, Map<String, PromptDefinition>> profiles,
            List<String> errors) {
        for (Map<String, PromptDefinition> byId : profiles.values()) {
            for (PromptDefinition def : byId.values()) {
                errors.addAll(PromptContractValidator.validateDefinition(def));
                PromptDefinition base = externalDefaults.getOrDefault(def.getId(),
                        builtinDefaults.get(def.getId()));
                if (base != null) {
                    errors.addAll(PromptContractValidator.validateProfileCompatibility(base, def));
                }
            }
        }
    }

    private void putChecked(Map<String, PromptDefinition> map, PromptDefinition def,
            List<String> errors) {
        if (StringUtils.isBlank(def.getId())) {
            errors.add("Missing prompt id in " + def.getLocation());
            return;
        }
        PromptDefinition existing = map.put(def.getId(), def);
        if (existing != null) {
            errors.add("Duplicate prompt id '" + def.getId() + "' in " + existing.getLocation()
                    + " and " + def.getLocation());
        }
    }

    private List<String> computeChangedIds(PromptSnapshot oldSnap, PromptSnapshot newSnap) {
        if (oldSnap == null) {
            return new ArrayList<>(newSnap.allPromptIds());
        }
        String activeProfile = getDefaultProfile();
        Map<String, String> oldFp = oldSnap.fingerprintMap(activeProfile);
        Map<String, String> newFp = newSnap.fingerprintMap(activeProfile);
        Set<String> allIds = new LinkedHashSet<>();
        allIds.addAll(oldFp.keySet());
        allIds.addAll(newFp.keySet());
        List<String> changed = new ArrayList<>();
        for (String id : allIds) {
            if (!Objects.equals(oldFp.get(id), newFp.get(id))) {
                changed.add(id);
            }
        }
        return changed;
    }

    private void startHotReloadWatcherIfNeeded() {
        if (properties.getHotReload() == null || !properties.getHotReload().isEnabled()
                || StringUtils.isBlank(properties.getExternalDir())) {
            return;
        }
        long interval = Math.max(1L, properties.getHotReload().getIntervalSeconds());
        this.hotReloadExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "s2-prompt-hot-reload");
            t.setDaemon(true);
            return t;
        });
        this.hotReloadExecutor.scheduleWithFixedDelay(this::checkAndReloadIfChanged,
                interval, interval, TimeUnit.SECONDS);
        log.info("PromptRegistry hot-reload watcher enabled: dir='{}', interval={}s",
                properties.getExternalDir(), interval);
    }

    private void checkAndReloadIfChanged() {
        try {
            String currentSig = computeExternalDirSignature();
            if (!Objects.equals(currentSig, lastExternalDirSignature)) {
                reload();
            }
        } catch (Exception e) {
            log.warn("PromptRegistry hot-reload poll failed: {}", e.getMessage());
        }
    }

    private String computeExternalDirSignature() {
        if (StringUtils.isBlank(properties.getExternalDir())) {
            return "";
        }
        Path root = Paths.get(properties.getExternalDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return "";
        }
        Map<String, String> entries = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .forEach(p -> {
                        try {
                            String rel = root.relativize(p).toString();
                            entries.put(rel, Files.getLastModifiedTime(p).toMillis()
                                    + ":" + Files.size(p));
                        } catch (IOException ignored) {
                            // Ignore transient file access errors during poll
                        }
                    });
        } catch (IOException e) {
            return lastExternalDirSignature;
        }
        return PromptMarkdownParser.shortSha256(entries.toString());
    }

    @PreDestroy
    public void shutdown() {
        if (hotReloadExecutor != null) {
            hotReloadExecutor.shutdownNow();
        }
    }

    private static String extractAfterMarker(String url, String marker) {
        int idx = url.indexOf(marker);
        return idx >= 0 ? url.substring(idx + marker.length()) : url;
    }

    private static String readResourceUtf8(Resource resource) throws IOException {
        try (InputStream is = resource.getInputStream()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

package com.tencent.supersonic.common.prompt;

import lombok.Getter;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Immutable snapshot of all loaded prompt definitions across built-in and external layers.
 */
@Getter
public class PromptSnapshot {

    private final Map<String, PromptDefinition> builtinDefaults;
    private final Map<String, Map<String, PromptDefinition>> builtinProfiles;
    private final Map<String, PromptDefinition> externalDefaults;
    private final Map<String, Map<String, PromptDefinition>> externalProfiles;
    private final Set<String> availableProfiles;
    private final Instant loadedAt;

    public PromptSnapshot(
            Map<String, PromptDefinition> builtinDefaults,
            Map<String, Map<String, PromptDefinition>> builtinProfiles,
            Map<String, PromptDefinition> externalDefaults,
            Map<String, Map<String, PromptDefinition>> externalProfiles,
            Instant loadedAt) {
        this.builtinDefaults = Collections.unmodifiableMap(new LinkedHashMap<>(builtinDefaults));
        this.builtinProfiles = freezeNested(builtinProfiles);
        this.externalDefaults = Collections.unmodifiableMap(new LinkedHashMap<>(externalDefaults));
        this.externalProfiles = freezeNested(externalProfiles);
        this.loadedAt = loadedAt == null ? Instant.now() : loadedAt;

        Set<String> profiles = new TreeSet<>();
        profiles.add(PromptRegistry.DEFAULT_PROFILE);
        profiles.addAll(this.builtinProfiles.keySet());
        profiles.addAll(this.externalProfiles.keySet());
        this.availableProfiles = Collections.unmodifiableSet(profiles);
    }

    /**
     * Resolves a prompt by ID and profile using the layered precedence chain:
     * External Profile -> External Default -> Builtin Profile -> Builtin Default.
     */
    public Optional<PromptDefinition> resolve(String promptId, String requestedProfile) {
        if (StringUtils.isBlank(promptId)) {
            return Optional.empty();
        }
        String profile = normalizeProfile(requestedProfile);
        boolean isCustomProfile = !PromptRegistry.DEFAULT_PROFILE.equals(profile);

        if (isCustomProfile) {
            PromptDefinition extProfile = getNested(externalProfiles, profile, promptId);
            if (extProfile != null) {
                return Optional.of(extProfile);
            }
        }
        PromptDefinition extDefault = externalDefaults.get(promptId);
        if (extDefault != null) {
            return Optional.of(extDefault);
        }
        if (isCustomProfile) {
            PromptDefinition biProfile = getNested(builtinProfiles, profile, promptId);
            if (biProfile != null) {
                return Optional.of(biProfile);
            }
        }
        return Optional.ofNullable(builtinDefaults.get(promptId));
    }

    public Set<String> allPromptIds() {
        Set<String> ids = new LinkedHashSet<>();
        ids.addAll(builtinDefaults.keySet());
        ids.addAll(externalDefaults.keySet());
        return Collections.unmodifiableSet(ids);
    }

    public Map<String, PromptDefinition> resolveAll(String requestedProfile) {
        Map<String, PromptDefinition> result = new LinkedHashMap<>();
        for (String id : allPromptIds()) {
            resolve(id, requestedProfile).ifPresent(def -> result.put(id, def));
        }
        return Collections.unmodifiableMap(result);
    }

    public Map<String, String> fingerprintMap(String requestedProfile) {
        Map<String, String> map = new LinkedHashMap<>();
        resolveAll(requestedProfile).forEach((id, def) -> map.put(id, def.fingerprint()));
        return map;
    }

    private static String normalizeProfile(String profile) {
        return StringUtils.isBlank(profile) ? PromptRegistry.DEFAULT_PROFILE : profile.trim();
    }

    private static PromptDefinition getNested(Map<String, Map<String, PromptDefinition>> nested,
            String profile, String id) {
        Map<String, PromptDefinition> byId = nested.get(profile);
        return byId == null ? null : byId.get(id);
    }

    private static Map<String, Map<String, PromptDefinition>> freezeNested(
            Map<String, Map<String, PromptDefinition>> source) {
        Map<String, Map<String, PromptDefinition>> copy = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((profile, byId) -> copy.put(profile,
                    Collections.unmodifiableMap(new LinkedHashMap<>(byId))));
        }
        return Collections.unmodifiableMap(copy);
    }
}

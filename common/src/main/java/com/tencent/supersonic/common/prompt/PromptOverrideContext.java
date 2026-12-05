package com.tencent.supersonic.common.prompt;

import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Thread-local override context for dev/test scenarios (gated by {@code s2.prompt.debug-override.enabled}).
 */
public final class PromptOverrideContext {

    private static final ThreadLocal<String> PROFILE_HOLDER = new ThreadLocal<>();
    private static final ThreadLocal<Map<String, String>> TEMPLATE_OVERRIDES = new ThreadLocal<>();

    private PromptOverrideContext() {
    }

    public static void setProfile(String profile) {
        if (StringUtils.isBlank(profile)) {
            PROFILE_HOLDER.remove();
        } else {
            PROFILE_HOLDER.set(profile.trim());
        }
    }

    public static String getProfile() {
        return PROFILE_HOLDER.get();
    }

    public static void putTemplateOverride(String promptId, String template) {
        if (StringUtils.isBlank(promptId) || template == null) {
            return;
        }
        Map<String, String> map = TEMPLATE_OVERRIDES.get();
        if (map == null) {
            map = new HashMap<>();
            TEMPLATE_OVERRIDES.set(map);
        }
        map.put(promptId, template);
    }

    public static String getTemplateOverride(String promptId) {
        Map<String, String> map = TEMPLATE_OVERRIDES.get();
        return map == null ? null : map.get(promptId);
    }

    public static Map<String, String> getAllTemplateOverrides() {
        Map<String, String> map = TEMPLATE_OVERRIDES.get();
        return map == null ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    public static void clear() {
        PROFILE_HOLDER.remove();
        TEMPLATE_OVERRIDES.remove();
    }
}

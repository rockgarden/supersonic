package com.tencent.supersonic.common.prompt;

import com.tencent.supersonic.common.pojo.enums.AppModule;
import org.apache.commons.lang3.StringUtils;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Parses Markdown prompt files with YAML Front-Matter into {@link PromptDefinition}.
 *
 * <p>Uses SnakeYAML {@link SafeConstructor} directly (safe deserialization and aligned with
 * Spring Boot 3.3's SnakeYAML 2.x runtime).
 *
 * <p>Line endings are normalized to {@code \n}. A single trailing POSIX EOF newline is stripped
 * so templates match both Java constants and Python loader output identically.
 */
public final class PromptMarkdownParser {

    private PromptMarkdownParser() {
    }

    @SuppressWarnings("unchecked")
    public static PromptDefinition parse(String rawContent, PromptSource source, String location,
            String inferredProfile) {
        if (rawContent == null) {
            throw new IllegalArgumentException("Prompt content is null: " + location);
        }
        String normalized = rawContent.replace("\r\n", "\n").replace("\r", "\n");
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("---\n")) {
            throw new IllegalArgumentException(
                    "Prompt file must start with YAML front-matter '---': " + location);
        }
        int closingIdx = findClosingDelimiter(normalized);
        if (closingIdx < 0) {
            throw new IllegalArgumentException(
                    "Prompt file is missing closing front-matter delimiter '---': " + location);
        }
        String yamlPart = normalized.substring(4, closingIdx);
        int bodyStart = closingIdx + 4; // skip "\n---"
        if (bodyStart < normalized.length() && normalized.charAt(bodyStart) == '\n') {
            bodyStart++;
        }
        String body = normalized.substring(bodyStart);
        if (body.endsWith("\n")) {
            body = body.substring(0, body.length() - 1);
        }

        Map<String, Object> meta;
        try {
            Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
            Object loaded = yaml.load(yamlPart);
            if (!(loaded instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(
                        "Front-matter must be a YAML mapping in " + location);
            }
            meta = (Map<String, Object>) loaded;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Failed to parse YAML front-matter in " + location + ": " + e.getMessage(), e);
        }

        String explicitProfile = asString(meta.get("profile"));
        String resolvedProfile = StringUtils.isNotBlank(explicitProfile)
                ? explicitProfile.trim()
                : StringUtils.defaultIfBlank(inferredProfile, PromptRegistry.DEFAULT_PROFILE);

        AppModule appModule = parseAppModule(asString(meta.get("module")), location);
        PromptScope scope = parseScope(asString(meta.get("scope")), location);

        Map<String, Object> vars = asMap(meta.get("variables"));
        Map<String, Object> contract = asMap(meta.get("outputContract"));

        return PromptDefinition.builder()
                .id(StringUtils.trimToNull(asString(meta.get("id"))))
                .name(StringUtils.trimToNull(asString(meta.get("name"))))
                .description(StringUtils.trimToNull(asString(meta.get("description"))))
                .module(appModule)
                .scope(scope)
                .defaultEnable(asBoolean(meta.get("defaultEnable")))
                .profile(resolvedProfile)
                .revision(asInt(meta.get("revision"), 1))
                .requiredVariables(asStringList(vars.get("required")))
                .optionalVariables(asStringList(vars.get("optional")))
                .literalPlaceholders(asStringList(vars.get("literals")))
                .outputContractType(StringUtils.trimToNull(asString(contract.get("type"))))
                .outputContractSchema(StringUtils.trimToNull(asString(contract.get("schema"))))
                .outputContractNote(StringUtils.trimToNull(asString(contract.get("note"))))
                .template(body)
                .source(source)
                .location(location)
                .contentHash(shortSha256(body))
                .build();
    }

    public static String shortSha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    (content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static int findClosingDelimiter(String normalized) {
        int searchFrom = 3; // index of '\n' after opening "---"
        while (searchFrom < normalized.length()) {
            int candidate = normalized.indexOf("\n---", searchFrom);
            if (candidate < 0) {
                return -1;
            }
            int after = candidate + 4;
            if (after == normalized.length() || normalized.charAt(after) == '\n') {
                return candidate;
            }
            searchFrom = after;
        }
        return -1;
    }

    private static AppModule parseAppModule(String raw, String location) {
        if (StringUtils.isBlank(raw)) {
            return AppModule.CHAT;
        }
        try {
            return AppModule.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid module '" + raw + "' in " + location, e);
        }
    }

    private static PromptScope parseScope(String raw, String location) {
        if (StringUtils.isBlank(raw)) {
            return PromptScope.SYSTEM_INTERNAL;
        }
        try {
            return PromptScope.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid scope '" + raw + "' in " + location, e);
        }
    }

    private static String asString(Object obj) {
        return obj == null ? null : String.valueOf(obj);
    }

    private static boolean asBoolean(Object obj) {
        if (obj instanceof Boolean b) {
            return b;
        }
        return obj != null && Boolean.parseBoolean(String.valueOf(obj));
    }

    private static int asInt(Object obj, int defaultValue) {
        if (obj instanceof Number n) {
            return n.intValue();
        }
        if (obj == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(String.valueOf(obj).trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Collections.emptyMap();
    }

    private static List<String> asStringList(Object obj) {
        if (!(obj instanceof Collection<?> col) || col.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>(col.size());
        for (Object item : col) {
            if (item != null && StringUtils.isNotBlank(String.valueOf(item))) {
                result.add(String.valueOf(item).trim());
            }
        }
        return Collections.unmodifiableList(result);
    }
}

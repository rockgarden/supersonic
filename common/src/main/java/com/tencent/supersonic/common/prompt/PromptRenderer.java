package com.tencent.supersonic.common.prompt;

import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Single-pass template renderer for {@link PromptDefinition} and custom override templates.
 *
 * <p>Uses regex single-pass replacement so variable values containing {@code {{...}}}, {@code $},
 * or {@code \} are never recursively re-expanded or corrupted. Literal placeholders declared in
 * front-matter (such as {@code {{slot}}}) are preserved verbatim.
 */
public final class PromptRenderer {

    private PromptRenderer() {
    }

    public static RenderedPrompt render(PromptDefinition definition, Map<String, ?> variables) {
        if (definition == null) {
            throw new IllegalArgumentException("PromptDefinition cannot be null");
        }
        Map<String, ?> safeVars = variables == null ? Collections.emptyMap() : variables;
        for (String req : definition.getRequiredVariables()) {
            if (!safeVars.containsKey(req)) {
                throw new IllegalArgumentException("Missing required prompt variable '" + req
                        + "' for prompt '" + definition.getId() + "' (profile="
                        + definition.getProfile() + ")");
            }
        }
        Set<String> literals = new HashSet<>(definition.getLiteralPlaceholders());
        String rendered = renderText(definition.getTemplate(), safeVars, literals);
        RenderedPrompt result = RenderedPrompt.builder()
                .promptId(definition.getId())
                .profile(definition.getProfile())
                .source(definition.getSource())
                .contentHash(definition.getContentHash())
                .location(definition.getLocation())
                .text(rendered)
                .estimatedTokens(estimateTokens(rendered))
                .build();
        PromptTraceContext.record(result);
        return result;
    }

    public static RenderedPrompt renderCustom(String promptId, String profile, PromptSource source,
            String customTemplate, Map<String, ?> variables, Set<String> literalPlaceholders) {
        Map<String, ?> safeVars = variables == null ? Collections.emptyMap() : variables;
        Set<String> safeLiterals =
                literalPlaceholders == null ? Collections.emptySet() : literalPlaceholders;
        String template = customTemplate == null ? "" : customTemplate;
        String rendered = renderText(template, safeVars, safeLiterals);
        RenderedPrompt result = RenderedPrompt.builder()
                .promptId(promptId)
                .profile(StringUtils.defaultIfBlank(profile, PromptRegistry.DEFAULT_PROFILE))
                .source(source == null ? PromptSource.AGENT_DB : source)
                .contentHash(PromptMarkdownParser.shortSha256(template))
                .location("custom:" + promptId)
                .text(rendered)
                .estimatedTokens(estimateTokens(rendered))
                .build();
        PromptTraceContext.record(result);
        return result;
    }

    public static String renderText(String template, Map<String, ?> variables,
            Set<String> literalPlaceholders) {
        if (StringUtils.isEmpty(template)) {
            return "";
        }
        Matcher matcher = PromptContractValidator.PLACEHOLDER_PATTERN.matcher(template);
        StringBuffer sb = new StringBuffer(template.length() + 64);
        while (matcher.find()) {
            String key = matcher.group(1).trim();
            if (literalPlaceholders != null && literalPlaceholders.contains(key)) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            if (variables != null && variables.containsKey(key)) {
                Object val = variables.get(key);
                String replacement = val == null ? "" : String.valueOf(val);
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            } else {
                // Keep unknown placeholders intact (e.g. custom DB prompts containing literal {{slot}})
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * Heuristic token estimator: ~1.5 chars per token for CJK characters and ~4 chars per token
     * for ASCII/Latin text. Useful for prompt preview & pipeline diagnostics.
     */
    public static int estimateTokens(String text) {
        if (StringUtils.isEmpty(text)) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) {
                cjk++;
            } else {
                other++;
            }
        }
        return (int) Math.ceil(cjk * 0.7 + other / 4.0);
    }
}

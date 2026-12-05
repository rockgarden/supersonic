package com.tencent.supersonic.common.prompt;

import dev.langchain4j.model.input.Prompt;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RenderedPrompt {

    private String promptId;
    private String profile;
    private PromptSource source;
    private String contentHash;
    private String location;
    private String text;
    private int estimatedTokens;

    public Prompt toLangChainPrompt() {
        return Prompt.from(text == null ? "" : text);
    }

    public String fingerprint() {
        String sourceLabel = source == null ? "unknown" : source.name().toLowerCase();
        String profileLabel = profile == null ? PromptRegistry.DEFAULT_PROFILE : profile;
        String hashLabel = contentHash == null ? "00000000" : contentHash;
        return promptId + "@" + profileLabel + ":" + sourceLabel + "#" + hashLabel;
    }

    public String metaSummary() {
        return "id=" + promptId + ", profile=" + profile + ", source=" + source
                + ", hash=" + contentHash + ", estTokens=" + estimatedTokens;
    }
}

package com.tencent.supersonic.common.prompt;

import com.tencent.supersonic.common.pojo.enums.AppModule;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class PromptDefinition {

    private String id;
    private String name;
    private String description;
    private AppModule module;
    @Builder.Default
    private PromptScope scope = PromptScope.SYSTEM_INTERNAL;
    private boolean defaultEnable;
    @Builder.Default
    private String profile = PromptRegistry.DEFAULT_PROFILE;
    @Builder.Default
    private int revision = 1;
    @Builder.Default
    private List<String> requiredVariables = new ArrayList<>();
    @Builder.Default
    private List<String> optionalVariables = new ArrayList<>();
    @Builder.Default
    private List<String> literalPlaceholders = new ArrayList<>();
    private String outputContractType;
    private String outputContractSchema;
    private String outputContractNote;
    private String template;
    private PromptSource source;
    private String location;
    private String contentHash;

    public String fingerprint() {
        String sourceLabel = source == null ? "unknown" : source.name().toLowerCase();
        String profileLabel = profile == null ? PromptRegistry.DEFAULT_PROFILE : profile;
        String hashLabel = contentHash == null ? "00000000" : contentHash;
        return id + "@" + profileLabel + ":" + sourceLabel + "#" + hashLabel;
    }
}

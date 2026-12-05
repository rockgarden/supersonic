package com.tencent.supersonic.common.prompt;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PromptReloadResult {

    private boolean success;
    private Instant reloadedAt;
    private int totalTemplates;
    @Builder.Default
    private List<String> availableProfiles = new ArrayList<>();
    @Builder.Default
    private List<String> changedIds = new ArrayList<>();
    @Builder.Default
    private List<String> errors = new ArrayList<>();
}

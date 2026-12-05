package com.tencent.supersonic.common.prompt;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "s2.prompt")
public class PromptProperties {

    private String profile = PromptRegistry.DEFAULT_PROFILE;

    private String externalDir = "";

    private HotReload hotReload = new HotReload();

    private DebugOverride debugOverride = new DebugOverride();

    @Data
    public static class HotReload {
        private boolean enabled = false;
        private long intervalSeconds = 5L;
    }

    @Data
    public static class DebugOverride {
        private boolean enabled = false;
    }
}

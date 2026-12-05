package com.tencent.supersonic.common.prompt;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(PromptProperties.class)
public class PromptConfig {

    @Bean
    public PromptRegistry promptRegistry(PromptProperties properties) {
        PromptRegistry registry = new PromptRegistry(properties);
        PromptRegistry.setActiveInstance(registry);
        return registry;
    }
}

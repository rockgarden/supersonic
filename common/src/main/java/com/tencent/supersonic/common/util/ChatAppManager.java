package com.tencent.supersonic.common.util;

import com.google.common.collect.Maps;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import org.springframework.beans.BeanUtils;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

public class ChatAppManager {
    private static final Map<String, ChatApp> chatApps = Maps.newConcurrentMap();

    public static void register(String key, ChatApp app) {
        ChatApp template = copyApp(app);
        if (template.getVersion() == null) {
            template.setVersion(1);
        }
        if (template.getStatus() == null) {
            template.setStatus("active");
        }
        chatApps.put(key, template);
    }

    public static Map<String, ChatApp> getAllApps(AppModule appType) {
        return chatApps.entrySet().stream().filter(e -> e.getValue().getAppModule().equals(appType))
                .collect(Collectors.toMap(Map.Entry::getKey,
                        e -> resolveLatestPrompt(e.getKey(), copyApp(e.getValue()))));
    }

    public static Optional<ChatApp> getApp(String appKey) {
        return chatApps.entrySet().stream().filter(e -> e.getKey().equals(appKey))
                .map(e -> resolveLatestPrompt(e.getKey(), copyApp(e.getValue()))).findFirst();
    }

    private static ChatApp resolveLatestPrompt(String appKey, ChatApp copy) {
        PromptRegistry.getInstance().find(appKey)
                .ifPresent(def -> copy.setPrompt(def.getTemplate()));
        return copy;
    }

    private static ChatApp copyApp(ChatApp source) {
        ChatApp copy = new ChatApp();
        BeanUtils.copyProperties(source, copy);
        if (source.getChatModelConfig() != null) {
            ChatModelConfig modelConfig = new ChatModelConfig();
            BeanUtils.copyProperties(source.getChatModelConfig(), modelConfig);
            copy.setChatModelConfig(modelConfig);
        }
        return copy;
    }
}

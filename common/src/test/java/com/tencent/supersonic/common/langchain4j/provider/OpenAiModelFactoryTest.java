package com.tencent.supersonic.common.langchain4j.provider;

import com.tencent.supersonic.common.pojo.ChatModelConfig;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

class OpenAiModelFactoryTest {

    @Test
    void reusesCachedModelForEquivalentConfig() {
        OpenAiModelFactory factory = new OpenAiModelFactory();
        ChatModelConfig config1 = baseConfig(30L);
        ChatModelConfig config2 = baseConfig(30L);

        ChatLanguageModel model1 = factory.createChatModel(config1);
        ChatLanguageModel model2 = factory.createChatModel(config2);

        assertSame(model1, model2);
    }

    @Test
    void mutatingOriginalConfigDoesNotCorruptCacheKey() {
        OpenAiModelFactory factory = new OpenAiModelFactory();
        ChatModelConfig mutableConfig = baseConfig(30L);

        ChatLanguageModel model30 = factory.createChatModel(mutableConfig);
        mutableConfig.setTimeOut(60L);
        ChatLanguageModel model60 = factory.createChatModel(mutableConfig);
        ChatLanguageModel model30Again = factory.createChatModel(baseConfig(30L));

        assertNotSame(model30, model60);
        assertSame(model30, model30Again);
    }

    @Test
    void handlesNullTimeOutWithoutNpe() {
        OpenAiModelFactory factory = new OpenAiModelFactory();
        ChatModelConfig config = baseConfig(null);

        ChatLanguageModel model = factory.createChatModel(config);

        assertNotNull(model);
    }

    private ChatModelConfig baseConfig(Long timeOut) {
        return ChatModelConfig.builder()
                .provider(OpenAiModelFactory.PROVIDER)
                .baseUrl("http://127.0.0.1:8080/v1")
                .apiKey("test-key")
                .modelName("qwen-test")
                .temperature(0.0)
                .maxRetries(2)
                .timeOut(timeOut)
                .enableThinking(false)
                .build();
    }
}

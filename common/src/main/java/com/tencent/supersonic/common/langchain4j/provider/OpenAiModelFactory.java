package com.tencent.supersonic.common.langchain4j.provider;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.EmbeddingModelConfig;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Service;
import java.time.Duration;

@Service
public class OpenAiModelFactory implements ModelFactory, InitializingBean {

    public static final String PROVIDER = "OPEN_AI";
    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL_NAME = "gpt-4o-mini";
    public static final String DEFAULT_EMBEDDING_MODEL_NAME = "text-embedding-ada-002";
    public static final String DEFAULT_API_VERSION = "2024-02-01";
    private static final int MAX_CHAT_MODEL_CACHE_SIZE = 128;
    private static final Duration CHAT_MODEL_CACHE_EXPIRE_AFTER_ACCESS = Duration.ofMinutes(30);

    private final Cache<ChatModelCacheKey, ChatLanguageModel> chatModelCache = Caffeine.newBuilder()
            .maximumSize(MAX_CHAT_MODEL_CACHE_SIZE)
            .expireAfterAccess(CHAT_MODEL_CACHE_EXPIRE_AFTER_ACCESS)
            .build();

    @Override
    public ChatLanguageModel createChatModel(ChatModelConfig modelConfig) {
        ChatModelCacheKey cacheKey = ChatModelCacheKey.from(modelConfig);
        return chatModelCache.get(cacheKey, key -> buildChatModel(key, modelConfig.keyDecrypt()));
    }

    private ChatLanguageModel buildChatModel(ChatModelCacheKey key, String decryptedApiKey) {
        Duration timeout = key.timeOut() != null ? Duration.ofSeconds(key.timeOut()) : null;
        OpenAiChatModel.OpenAiChatModelBuilder openAiChatModelBuilder = OpenAiChatModel.builder()
                .baseUrl(key.baseUrl()).modelName(key.modelName())
                .apiKey(decryptedApiKey).apiVersion(key.apiVersion())
                .temperature(key.temperature()).topP(key.topP())
                .maxRetries(key.maxRetries())
                .timeout(timeout)
                .logRequests(key.logRequests())
                .logResponses(key.logResponses())
                .enableThinking(key.enableThinking())
                .reasoningEffort(key.reasoningEffort());
        if (Boolean.TRUE.equals(key.jsonFormat())) {
            openAiChatModelBuilder.strictJsonSchema(true)
                    .responseFormat(key.jsonFormatType());
        }
        return openAiChatModelBuilder.build();
    }

    @Override
    public OpenAiStreamingChatModel createChatStreamingModel(ChatModelConfig modelConfig) {
        Duration timeout = modelConfig.getTimeOut() != null
                ? Duration.ofSeconds(modelConfig.getTimeOut()) : null;
        return OpenAiStreamingChatModel.builder().baseUrl(modelConfig.getBaseUrl())
                .modelName(modelConfig.getModelName()).apiKey(modelConfig.keyDecrypt())
                .temperature(modelConfig.getTemperature()).topP(modelConfig.getTopP())
                .timeout(timeout)
                .logRequests(modelConfig.getLogRequests())
                .logResponses(modelConfig.getLogResponses()).build();
    }

    @Override
    public EmbeddingModel createEmbeddingModel(EmbeddingModelConfig embeddingModel) {
        return OpenAiEmbeddingModel.builder().baseUrl(embeddingModel.getBaseUrl())
                .apiKey(embeddingModel.getApiKey()).modelName(embeddingModel.getModelName())
                .maxRetries(embeddingModel.getMaxRetries())
                .logRequests(embeddingModel.getLogRequests())
                .logResponses(embeddingModel.getLogResponses()).build();
    }

    @Override
    public void afterPropertiesSet() {
        ModelProvider.add(PROVIDER, this);
    }

    private record ChatModelCacheKey(
            String baseUrl,
            String modelName,
            String apiKey,
            String apiVersion,
            Double temperature,
            Double topP,
            Integer maxRetries,
            Long timeOut,
            Boolean logRequests,
            Boolean logResponses,
            Boolean enableThinking,
            String reasoningEffort,
            Boolean jsonFormat,
            String jsonFormatType) {

        static ChatModelCacheKey from(ChatModelConfig config) {
            boolean jsonFormatEnabled = Boolean.TRUE.equals(config.getJsonFormat());
            return new ChatModelCacheKey(
                    config.getBaseUrl(),
                    config.getModelName(),
                    config.getApiKey(),
                    config.getApiVersion(),
                    config.getTemperature(),
                    config.getTopP(),
                    config.getMaxRetries(),
                    config.getTimeOut(),
                    config.getLogRequests(),
                    config.getLogResponses(),
                    config.getEnableThinking() != null ? config.getEnableThinking() : false,
                    config.getReasoningEffort(),
                    jsonFormatEnabled,
                    jsonFormatEnabled ? config.getJsonFormatType() : null);
        }
    }
}

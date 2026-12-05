package com.tencent.supersonic.headless.server.modeller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.common.config.ChatModel;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.service.ChatModelService;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.DbSchema;
import com.tencent.supersonic.headless.api.pojo.ModelSchema;
import com.tencent.supersonic.headless.api.pojo.request.ModelBuildReq;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import dev.langchain4j.service.AiServices;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.core.io.Resource;

import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Slf4j
public class LLMSemanticModeller implements SemanticModeller {

    public static final String APP_KEY = "BUILD_DATA_MODEL";

    private static final String SYS_EXEMPLAR_FILE = "s2-buildModel-exemplar.json";

    public static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    private final ObjectMapper objectMapper = JsonUtil.INSTANCE.getObjectMapper();

    public LLMSemanticModeller() {
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("构造数据语义模型")
                .appModule(AppModule.HEADLESS).description("通过大模型来构造数据语义模型").enable(true).build());
    }

    interface ModelSchemaExtractor {
        ModelSchema generateModelSchema(String text);
    }

    @Override
    public void build(DbSchema dbSchema, List<DbSchema> dbSchemas, ModelSchema modelSchema,
            ModelBuildReq modelBuildReq) {
        if (!modelBuildReq.isBuildByLLM()) {
            return;
        }
        Optional<ChatApp> chatApp = ChatAppManager.getApp(APP_KEY);
        if (!chatApp.isPresent() || !chatApp.get().isEnable()) {
            return;
        }

        List<DbSchema> otherDbSchema = getOtherDbSchema(dbSchema, dbSchemas);
        ModelSchemaExtractor extractor =
                AiServices.create(ModelSchemaExtractor.class, getChatModel(modelBuildReq));
        Prompt prompt = generatePrompt(dbSchema, otherDbSchema, chatApp.get());
        modelSchema = extractor.generateModelSchema(prompt.toUserMessage().singleText());
        log.info("dbSchema:  {}\n otherRelatedDBSchema:{}\n modelSchema: {}",
                JsonUtil.toString(dbSchema), JsonUtil.toString(otherDbSchema),
                JsonUtil.toString(modelSchema));
    }

    private List<DbSchema> getOtherDbSchema(DbSchema curSchema, List<DbSchema> dbSchemas) {
        return dbSchemas.stream()
                .filter(dbSchema -> !dbSchema.getTable().equals(curSchema.getTable()))
                .collect(Collectors.toList());
    }

    private ChatLanguageModel getChatModel(ModelBuildReq modelBuildReq) {
        ChatModelConfig chatModelConfig = modelBuildReq.getChatModelConfig();
        if (chatModelConfig == null) {
            ChatModelService chatModelService = ContextUtils.getBean(ChatModelService.class);
            ChatModel chatModel = chatModelService.getChatModel(modelBuildReq.getChatModelId());
            chatModelConfig = chatModel.getConfig();
        }
        return ModelProvider.getChatModel(chatModelConfig);
    }

    private Prompt generatePrompt(DbSchema dbSchema, List<DbSchema> otherDbSchema,
            ChatApp chatApp) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("exemplar", loadExemplars());
        variable.put("DBSchema", JsonUtil.toString(dbSchema));
        variable.put("otherRelatedDBSchema", JsonUtil.toString(otherDbSchema));
        return PromptRegistry.getInstance()
                .render(APP_KEY, null, chatApp.getPrompt(), variable)
                .toLangChainPrompt();
    }

    private String loadExemplars() {
        Environment environment = ContextUtils.getBean(Environment.class);
        String enableExemplarLoading =
                environment.getProperty("s2.model.building.exemplars.enabled");
        if (Boolean.FALSE.equals(Boolean.parseBoolean(enableExemplarLoading))) {
            log.info("Not enable load model-building exemplars");
            return "";
        }
        try {
            Resource resource = PromptRegistry.getInstance()
                    .resolveProfiledResource(SYS_EXEMPLAR_FILE);
            if (resource.exists()) {
                try (InputStream inputStream = resource.getInputStream()) {
                    return objectMapper
                            .writeValueAsString(objectMapper.readValue(inputStream, Object.class));
                }
            }
        } catch (Exception e) {
            log.error("Failed to load model-building system exemplars", e);
        }
        return "";
    }

}

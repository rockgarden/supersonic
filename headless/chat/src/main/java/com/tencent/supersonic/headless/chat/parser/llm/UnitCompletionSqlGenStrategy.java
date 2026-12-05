package com.tencent.supersonic.headless.chat.parser.llm;

import com.alibaba.fastjson2.JSON;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.AiServices;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class UnitCompletionSqlGenStrategy extends SqlGenStrategy {

    public static final String UNIT_COMPLETION_APP_KEY = "UNIT_COMPLETION_PARSER";
    private static final String NO_UNIT_SENTINEL = "__NO_UNIT__";

    private final Cache<String, String> unitCache = CacheBuilder.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(6, TimeUnit.HOURS)
            .build();

    @Autowired
    private ParserConfig parserConfig;

    public static final String UNIT_COMPLETION_INSTRUCTION ="#Role: You are an expert in data field unit identification and completion.\n"
            + "#Task: Given a JSON list of data fields, identify which ones need units added based on their names, and return the updated JSON list.\n"
            + "#Rules:\n"
            + "1. **Target Condition**: Only assign units to fields where `showType` is 'NUMBER' AND `unit` is null or empty string (\"\").\n"
            + "2. **Unit Inference**: Analyze the field `name` to determine the most appropriate Chinese unit. Common units include: '个', '台', '辆', '件', '万元', '吨', '公里', '%', '人', '次', '座', '公顷', '平方米', etc.\n"
            + "3. **Format Constraint**: You MUST return a valid JSON array that has the EXACT SAME structure and properties as the input schema. Do NOT add any extra fields, do NOT remove any existing fields, and do NOT change the data types of existing fields.\n"
            + "4. **Output Constraint**: Return ONLY the raw JSON array. Do NOT include any markdown formatting (like ```json), explanations, greetings, or any other text outside the JSON structure.\n"
            + "\n#Input Schema:\n{{schema}}\n"
            + "\n#Output: Complete the missing units for NUMBER type fields and return the updated JSON list.";
           /* "#Role: You are an expert in data field unit identification and completion."
                    + "\n#Task: Given a list of data fields, identify which ones need units added based on their names."
                    + "\n#Rules:"
                    + "\n1. Only assign units to fields with showType 'NUMBER' and empty/null unit value."
                    + "\n2. Analyze the field name to determine the most appropriate unit."
                    + "\n3. Common units: '个', '台', '辆', '件', '万元', '吨', '公里', '%', '人', '次', etc."
                    + "\n4. Return the updated list with units filled for NUMBER type fields."
                    + "\n5. Keep all other field properties unchanged."
                    + "\n\nExample Input Schema: {{schema}}"
                    + "\nComplete the missing units for NUMBER type fields.";*/

    public UnitCompletionSqlGenStrategy() {
        ChatAppManager.register(UNIT_COMPLETION_APP_KEY, ChatApp.builder()
                .prompt(UNIT_COMPLETION_INSTRUCTION)
                .name("单位补全解析器")
                .appModule(AppModule.CHAT)
                .description("使用大模型智能补全数据字段的单位信息")
                .enable(true)
                .build());
    }

   /* @Data
    static class UnitCompletionResult {
        @Description("包含补全单位的更新后的字段列表")
        private List<Map<String, Object>> updatedFields;
    }

    interface UnitCompletionExtractor {
        UnitCompletionResult completeUnits(String schemaText);
    }*/
    @Data
    static class UnitCompletionResult {
        @Description("包含补全单位的更新后的字段列表")
        private List<Map<String, Object>> updatedFields;
    }

    // 添加一个简单的包装类来避免泛型问题
    @Data
    static class SimpleUnitCompletionResult {
        private String jsonResult;
    }

    interface UnitCompletionExtractor {
        String completeUnits(String schemaText); // 改为返回String
    }

    public List<Map<String, Object>> completeFieldUnits(List<Map<String, Object>> fields) {
        if (fields == null || fields.isEmpty()) {
            return fields;
        }

        // 先过滤出真正缺失单位的 NUMBER 列，优先命中本地缓存，避免纯维度列或重复查询调用 LLM
        List<Integer> uncachedIndexes = new ArrayList<>();
        List<Map<String, Object>> uncachedFields = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            Map<String, Object> field = fields.get(i);
            if (!needsUnitCompletion(field)) {
                continue;
            }
            String cacheKey = buildUnitCacheKey(field);
            String cachedUnit = unitCache.getIfPresent(cacheKey);
            if (cachedUnit != null) {
                if (!NO_UNIT_SENTINEL.equals(cachedUnit)) {
                    field.put("unit", cachedUnit);
                }
                continue;
            }
            uncachedIndexes.add(i);
            uncachedFields.add(field);
        }
        if (uncachedFields.isEmpty()) {
            return fields;
        }

        // 构建需要处理的字段JSON字符串（仅发送待补全的未命中缓存列）
        String schemaJson = buildSchemaJson(uncachedFields);

        // 获取聊天应用配置
        Optional<ChatApp> chatAppOptional = ChatAppManager.getApp(UNIT_COMPLETION_APP_KEY);

        if (!chatAppOptional.isPresent()) {
            log.warn("Unit completion app not found");
            return fields; // 返回原始字段列表
        }
        ChatApp chatApp = chatAppOptional.get();

        ChatModelConfig chatModelConfig = chatApp.getChatModelConfig();
        if (chatModelConfig != null && parserConfig != null
                && !StringUtils.isBlank(parserConfig.getParameterValue(ParserConfig.PARSER_FORMAT_JSON_TYPE))) {
            chatModelConfig.setJsonFormat(true);
            chatModelConfig.setJsonFormatType(parserConfig.getParameterValue(ParserConfig.PARSER_FORMAT_JSON_TYPE));
        }

        ChatLanguageModel chatLanguageModel = getChatLanguageModel(chatModelConfig);

        // 使用简单的字符串提取器
        interface SimpleExtractor {
            String completeUnits(String schemaText);
        }

        SimpleExtractor extractor = AiServices.create(SimpleExtractor.class, chatLanguageModel);

        // 准备提示变量
        Map<String, Object> variables = new HashMap<>();
        variables.put("schema", schemaJson);

        // 生成提示
        String promptTemplate = chatApp.getPrompt();
        Prompt prompt = PromptTemplate.from(promptTemplate).apply(variables);

        // 调用LLM进行单位补全
        try {
            String resultStr = extractor.completeUnits(prompt.toUserMessage().singleText());
            log.info("Unit completion result string: {}", resultStr);

            if (resultStr != null && !resultStr.isEmpty()) {
                List<Map<String, Object>> completedSubset = parseJsonResult(resultStr, uncachedFields);
                if (completedSubset != null && completedSubset.size() == uncachedIndexes.size()) {
                    for (int idx = 0; idx < uncachedIndexes.size(); idx++) {
                        int targetIndex = uncachedIndexes.get(idx);
                        Map<String, Object> completed = completedSubset.get(idx);
                        Map<String, Object> original = fields.get(targetIndex);
                        Object unitObj = completed == null ? null : completed.get("unit");
                        String unitStr = unitObj == null ? null : String.valueOf(unitObj).trim();
                        if (StringUtils.isNotBlank(unitStr)) {
                            original.put("unit", unitStr);
                            unitCache.put(buildUnitCacheKey(original), unitStr);
                        } else {
                            unitCache.put(buildUnitCacheKey(original), NO_UNIT_SENTINEL);
                        }
                    }
                }
                return fields;
            } else {
                log.warn("No unit completion result returned");
                return fields;
            }
        } catch (Exception e) {
            log.error("Error during unit completion: ", e);
            return fields; // 发生错误时返回原始字段列表
        }
    }

    static boolean needsUnitCompletion(Map<String, Object> field) {
        if (field == null) {
            return false;
        }
        Object showType = field.get("showType");
        Object unit = field.get("unit");
        return "NUMBER".equals(showType)
                && (unit == null || StringUtils.isBlank(String.valueOf(unit)));
    }

    static String buildUnitCacheKey(Map<String, Object> field) {
        String modelId = field.get("modelId") == null ? "" : String.valueOf(field.get("modelId"));
        String bizName = field.get("bizName") == null ? "" : String.valueOf(field.get("bizName"));
        String name = field.get("name") == null ? "" : String.valueOf(field.get("name"));
        return modelId + "|" + bizName + "|" + name;
    }

    void clearCache() {
        unitCache.invalidateAll();
    }

    private List<Map<String, Object>> parseJsonResult(String resultStr, List<Map<String, Object>> originalFields) {
        try {
            List<Map<String, Object>> listMap = JSON.parseObject(resultStr,
                    new com.alibaba.fastjson2.TypeReference<List<Map<String, Object>>>() {}.getType());
            return listMap;
        } catch (Exception e) {
            log.error("Failed to parse unit completion result: ", e);
            return originalFields;
        }
    }

    String buildSchemaJson(List<Map<String, Object>> fields) {
        return JSON.toJSONString(fields);
    }

    @Override
    public LLMResp generate(LLMReq llmReq) {
        throw new UnsupportedOperationException("This strategy is designed for unit completion only, not full SQL generation.");
    }

    @Override
    public void afterPropertiesSet() {
        // 可以注册到工厂中，如果有特定的类型标识
        // SqlGenStrategyFactory.addSqlGenerationForFactory(LLMReq.SqlGenType.UNIT_COMPLETION, this);
    }
}
package com.tencent.supersonic.headless.server.utils;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.tencent.supersonic.headless.api.pojo.SchemaItem;
import com.tencent.supersonic.headless.api.pojo.request.ModelDescReq;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
@Slf4j
public class AliasGenerateHelper {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String PROMPT_DIMENSION_DESC = "DIMENSION_DESC";
    public static final String PROMPT_METRIC_DESC = "METRIC_DESC";
    public static final String PROMPT_DATASET_DESC = "DATASET_DESC";
    public static final String PROMPT_MODEL_DESC = "MODEL_DESC";
    public static final String PROMPT_NAME_ALIAS = "NAME_ALIAS";
    public static final String PROMPT_VALUE_ALIAS = "VALUE_ALIAS";

    public String generateAlias(String mockType, String name, String bizName, String table,
            String desc) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("table", table);
        variable.put("name", name);
        variable.put("field", bizName);
        variable.put("type", mockType);
        variable.put("desc", desc);

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_NAME_ALIAS, variable)
                .toLangChainPrompt();
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog, "AliasGenerateHelper.generateAlias", null,
                prompt.text(), response);
        return response;
    }

    public String generateDimensionValueAlias(String json) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("values", json);

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_VALUE_ALIAS, variable)
                .toLangChainPrompt();
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog, "AliasGenerateHelper.generateValueAlias",
                null, prompt.text(), response);


        return response;
    }

    public String generateDimensionDescription(String name, String bizName, String alias,
            String type, Integer sensitiveLevel, String desc, String customPrompt) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("name", name != null ? name : "");
        variable.put("field", bizName != null ? bizName : "");
        variable.put("alias", alias != null ? alias : "");
        variable.put("type", type != null ? type : "");
        variable.put("sensitiveLevel", sensitiveLevel != null ? sensitiveLevel : 0);
        variable.put("desc", desc != null ? desc : "");

        variable.put("customPrompt", formatCustomPromptPrefix(customPrompt));

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_DIMENSION_DESC, variable)
                .toLangChainPrompt();
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog,
                "AliasGenerateHelper.generateDimensionDescription", null, prompt.text(), response);
        return response != null ? response.trim() : "";
    }

    public String generateMetricDescription(String name, String bizName, String alias,
            String desc, String customPrompt) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("name", name != null ? name : "");
        variable.put("bizName", bizName != null ? bizName : "");
        variable.put("alias", alias != null ? alias : "");
        variable.put("desc", desc != null ? desc : "");

        variable.put("customPrompt", formatCustomPromptPrefix(customPrompt));

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_METRIC_DESC, variable)
                .toLangChainPrompt();
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog,
                "AliasGenerateHelper.generateMetricDescription", null, prompt.text(), response);
        return response != null ? response.trim() : "";
    }

    public String generateDataSetDescription(String name, String bizName, List<String> dimensions,
            List<String> metrics, String desc, String customPrompt) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("name", name != null ? name : "");
        variable.put("bizName", bizName != null ? bizName : "");
        variable.put("dimensions", dimensions != null ? JSON.toJSONString(dimensions) : "[]");
        variable.put("metrics", metrics != null ? JSON.toJSONString(metrics) : "[]");
        variable.put("desc", desc != null ? desc : "");

        variable.put("customPrompt", formatCustomPromptPrefix(customPrompt));

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_DATASET_DESC, variable)
                .toLangChainPrompt();
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog,
                "AliasGenerateHelper.generateDataSetDescription", null, prompt.text(), response);
        return response != null ? response.trim() : "";
    }

    public String generateModelDescription(ModelDescReq req) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("name", StringUtils.defaultString(req.getName()));
        variable.put("bizName", StringUtils.defaultString(req.getBizName()));
        variable.put("description", StringUtils.defaultString(req.getDescription()));
        variable.put("dimensions", JSON.toJSONString(toDescriptionMetadata(req.getDimensions())));
        variable.put("metrics", JSON.toJSONString(toDescriptionMetadata(req.getMetrics())));
        variable.put("customPrompt", formatCustomPromptPrefix(req.getPrompt()));

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_MODEL_DESC, variable)
                .toLangChainPrompt();
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog,
                "AliasGenerateHelper.generateModelDescription", null, prompt.text(), response);
        return response != null ? response.trim() : "";
    }

    private String formatCustomPromptPrefix(String customPrompt) {
        if (StringUtils.isBlank(customPrompt)) {
            return "";
        }
        String profile = PromptRegistry.getInstance().getActiveProfile();
        if (profile != null && profile.toLowerCase().startsWith("en")) {
            return "Additional requirement: " + customPrompt + "; ";
        }
        return "补充提示词要求: " + customPrompt + "；";
    }

    private List<Map<String, String>> toDescriptionMetadata(List<SchemaItem> items) {
        if (items == null) {
            return List.of();
        }
        return items.stream().map(item -> {
            Map<String, String> metadata = new HashMap<>();
            metadata.put("name", StringUtils.defaultString(item.getName()));
            metadata.put("bizName", StringUtils.defaultString(item.getBizName()));
            metadata.put("description", StringUtils.defaultString(item.getDescription()));
            return metadata;
        }).collect(Collectors.toList());
    }

    private String getChatCompletion(Prompt prompt) {
        //SystemMessage from = prompt.toSystemMessage();
        UserMessage from = prompt.toUserMessage("p*");

        ChatLanguageModel chatLanguageModel = ModelProvider.getChatModel();
        Response<AiMessage> response = chatLanguageModel.generate(from);
        return response.content().text();
    }

    private static String extractString(String targetString, String left, String right,
            Boolean exclusionFlag) {
        if (targetString == null || left == null || right == null || exclusionFlag == null) {
            return targetString;
        }
        if (left.equals(right)) {
            int firstIndex = targetString.indexOf(left);
            if (firstIndex == -1) {
                return null;
            }
            int secondIndex = targetString.indexOf(left, firstIndex + left.length());
            if (secondIndex == -1) {
                return null;
            }
            String extractedString =
                    targetString.substring(firstIndex + left.length(), secondIndex);
            if (!exclusionFlag) {
                extractedString = left + extractedString + right;
            }
            return extractedString;
        } else {
            int leftIndex = targetString.indexOf(left);
            if (leftIndex == -1) {
                return null;
            }
            int start = leftIndex + left.length();
            int rightIndex = targetString.indexOf(right, start);
            if (rightIndex == -1) {
                return null;
            }
            String extractedString = targetString.substring(start, rightIndex);
            if (!exclusionFlag) {
                extractedString = left + extractedString + right;
            }
            return extractedString;
        }
    }

    public static String extractJsonStringFromAiMessage(String aiMessage) {
        class BoundaryPattern {
            final String left;
            final String right;
            final Boolean exclusionFlag;

            public BoundaryPattern(String start, String end, Boolean includeMarkers) {
                this.left = start;
                this.right = end;
                this.exclusionFlag = includeMarkers;
            }
        }
        BoundaryPattern[] patterns = {
                        // 不做任何匹配
                        new BoundaryPattern(null, null, null),
                        // ```{"name":"Alice","age":25,"city":"NewYork"}```
                        new BoundaryPattern("```", "```", true),
                        // ```json {"name":"Alice","age":25,"city":"NewYork"}```
                        new BoundaryPattern("```json", "```", true),
                        // ```JSON {"name":"Alice","age":25,"city":"NewYork"}```
                        new BoundaryPattern("```JSON", "```", true),
                        // {"name":"Alice","age":25,"city":"NewYork"}
                        new BoundaryPattern("{", "}", false),
                        // ["Alice", "Bob"]
                        new BoundaryPattern("[", "]", false)};
        for (BoundaryPattern pattern : patterns) {
            String extracted =
                    extractString(aiMessage, pattern.left, pattern.right, pattern.exclusionFlag);
            if (extracted == null) {
                continue;
            }
            // 判断是否能解析为Object或者Array
            try {
                JSON.parseObject(extracted);
                return extracted;
            } catch (JSONException ignored) {
                // ignored
            }
            try {
                JSON.parseArray(extracted);
                return extracted;
            } catch (JSONException ignored) {
                // ignored
            }
        }
        throw new JSONException("json extract failed");
    }
}

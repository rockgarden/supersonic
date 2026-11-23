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

    private static final String DIMENSION_DESC_INSTRUCTION = ""
            + "#Role: 你是一位专业的数据建模专家和数据分析师。"
            + "\n#Task: 请根据提供的维度元数据（维度名称、英文名/字段名、别名、维度类型、敏感度等级）以及当前的已有描述，生成一段清晰、规范、专业的业务维度描述。"
            + "\n#Rules:"
            + "1. 准确表达维度的业务含义、统计口径和典型使用场景；"
            + "2. 如果已有维度描述，可在其基础上进行润色、扩充和优化，使其更严谨规范；若已有描述为空，请依据名称和元数据进行合理推断；"
            + "3. 结合敏感度和类型补充格式规范或使用注意（如适用）；"
            + "4. {{customPrompt}}"
            + "5. 语言精炼通顺，请直接输出最终生成的维度描述正文文本，不要包含任何前缀、问候语、Markdown格式说明或解释性废话。"
            + "\n#Metadata: {'name':'{{name}}', 'field':'{{field}}', 'alias':'{{alias}}', 'type':'{{type}}', 'sensitiveLevel':'{{sensitiveLevel}}', 'currentDesc':'{{desc}}'}"
            + "\n#Output:";

    private static final String METRIC_DESC_INSTRUCTION = ""
            + "#Role: 你是一位专业的数据建模专家、企业指标体系架构师与数据分析师。"
            + "\n#Task: 请根据提供的指标元数据（指标名称、英文名称、别名）以及当前的已有口径，生成一段清晰、规范、专业的指标业务口径描述。"
            + "\n#Rules:"
            + "1. 准确阐述指标的业务定义、统计含义与度量逻辑（说明该指标度量了什么、如何统计与聚合）；"
            + "2. 结合业务场景说明该指标在日常经营分析、报表统计或监控中的典型应用价值；"
            + "3. 如果已有业务口径，可在其基础上进行润色、扩充和专业优化；若已有口径为空，请依据指标名称、英文名称和别名进行合理推断；"
            + "4. {{customPrompt}}"
            + "5. 语言精炼通顺，请直接输出最终生成的指标业务口径正文文本，不要包含任何前缀、问候语、Markdown格式标记或解释性说明。"
            + "\n#Metadata: {'name':'{{name}}', 'bizName':'{{bizName}}', 'alias':'{{alias}}', 'currentDesc':'{{desc}}'}"
            + "\n#Output:";

    private static final String DATASET_DESC_INSTRUCTION = ""
            + "#Role: 你是一位专业的数据建模专家、企业指标体系架构师与数据分析师。"
            + "\n#Task: 请根据提供的数据集元数据（数据集名称、英文名、包含的维度列表、包含的指标列表）以及当前的已有描述，生成一段清晰、规范、专业的数据集业务描述。"
            + "\n#Rules:"
            + "1. 准确概述该数据集所承载的核心业务主题、数据分析领域与业务应用场景；"
            + "2. 结合所包含的关键维度（分析下钻视角）与核心指标（衡量业务成果），说明该数据集能够支持哪些典型的报表统计、多维分析或决策洞察；"
            + "3. 如果已有数据集描述，可在其基础上进行润色、扩充和专业优化；若已有描述为空，请依据数据集名称以及维度、指标列表进行合理推断；"
            + "4. {{customPrompt}}"
            + "5. 语言精炼通顺，请直接输出最终生成的数据集描述正文文本，严禁包含任何前缀、问候语、Markdown格式标记（如```）或解释性废话。"
            + "\n#Metadata: {'name':'{{name}}', 'bizName':'{{bizName}}', 'dimensions':{{dimensions}}, 'metrics':{{metrics}}, 'currentDesc':'{{desc}}'}"
            + "\n#Output:";

    private static final String MODEL_DESC_INSTRUCTION = ""
            + "#Role: 你是一位专业的数据建模专家与企业数据分析师。"
            + "\n#Task: 根据模型中文名、英文名、已有描述以及模型包含的维度和指标信息，生成面向 ChatBI 应用的模型业务描述。"
            + "\n#Rules:"
            + "1. 准确概括模型承载的核心业务主题、分析领域和典型业务场景；"
            + "2. 结合维度的分析视角和指标的度量内容，说明模型可支持的常见分析与决策；"
            + "3. 优先保留并规范已有描述中的准确信息，不得编造元数据中没有依据的业务事实；"
            + "4. {{customPrompt}}"
            + "5. 输出中文、表达简洁规范，最多 200 个汉字；"
            + "6. 只输出最终模型描述正文，不要包含前缀、问候语、Markdown 或解释。"
            + "\n#Metadata: {'name':'{{name}}', 'bizName':'{{bizName}}', 'currentDesc':'{{description}}', 'dimensions':{{dimensions}}, 'metrics':{{metrics}}}"
            + "\n#Output:";

    private static final String NAME_ALIAS_INSTRUCTION = ""
            + "#Role: You are a professional data analyst specializing in metrics and dimensions."
            + "\n#Task: You will be provided with metadata about a metric or dimension, please help "
            + "generate a few aliases in the same language as its `fieldName`." + "\n#Rules:"
            + "1. Please do not generate aliases like xxx1, xxx2, xxx3."
            + "2. Please do not generate aliases that are the same as the original names of metrics/dimensions."
            + "3. Please do not generate aliases in English."
            + "4. Please pay attention to the quality of the generated aliases and "
            + "avoid creating aliases that look like test data."
            + "5. Please output as a json string array."
            + "\n#Metadata: {'table':'{{table}}', 'name':'{{name}}', 'type':'{{type}}', "
            + "'field':'field', 'description':'{{desc}}'}" + "\n#Output:";

    private static final String VALUE_ALIAS_INSTRUCTION =
            "" + "\n#Role: You are a professional data analyst."
                    + "\n#Task: You will be provided with a json array of dimension values,"
                    + "please help generate a few aliases for each value." + "\n#Rule:"
                    + "1. ALWAYS output json array for each value."
                    + "2. The aliases should be in the same language as its original value."
                    + "\n#Exemplar:" + "Values: [\\\"qq_music\\\",\\\"kugou_music\\\"], "
                    + "Output: {\\\"tran\\\":[\\\"qq音乐\\\",\\\"酷狗音乐\\\"],"
                    + "         \\\"alias\\\":{\\\"qq_music\\\":[\\\"q音\\\",\\\"qq音乐\\\"],"
                    + "         \\\"kugou_music\\\":[\\\"kugou\\\",\\\"酷狗\\\"]}}"
                    + "\nValues: {{values}}, Output:";

    public String generateAlias(String mockType, String name, String bizName, String table,
            String desc) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("table", table);
        variable.put("name", name);
        variable.put("field", bizName);
        variable.put("type", mockType);
        variable.put("desc", desc);

        Prompt prompt = PromptTemplate.from(NAME_ALIAS_INSTRUCTION).apply(variable);
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog, "AliasGenerateHelper.generateAlias", null,
                prompt.text(), response);
        return response;
    }

    public String generateDimensionValueAlias(String json) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("values", json);

        Prompt prompt = PromptTemplate.from(VALUE_ALIAS_INSTRUCTION).apply(variable);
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

        if (StringUtils.isNotBlank(customPrompt)) {
            variable.put("customPrompt", "补充提示词要求: " + customPrompt + "；");
        } else {
            variable.put("customPrompt", "");
        }

        Prompt prompt = PromptTemplate.from(DIMENSION_DESC_INSTRUCTION).apply(variable);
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

        if (StringUtils.isNotBlank(customPrompt)) {
            variable.put("customPrompt", "补充提示词要求: " + customPrompt + "；");
        } else {
            variable.put("customPrompt", "");
        }

        Prompt prompt = PromptTemplate.from(METRIC_DESC_INSTRUCTION).apply(variable);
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

        if (StringUtils.isNotBlank(customPrompt)) {
            variable.put("customPrompt", "补充提示词要求: " + customPrompt + "；");
        } else {
            variable.put("customPrompt", "");
        }

        Prompt prompt = PromptTemplate.from(DATASET_DESC_INSTRUCTION).apply(variable);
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
        if (StringUtils.isNotBlank(req.getPrompt())) {
            variable.put("customPrompt", "补充提示词要求: " + req.getPrompt() + "；");
        } else {
            variable.put("customPrompt", "");
        }

        Prompt prompt = PromptTemplate.from(MODEL_DESC_INSTRUCTION).apply(variable);
        String response = getChatCompletion(prompt);
        KeyPipelineLogUtils.logModelCall(keyPipelineLog,
                "AliasGenerateHelper.generateModelDescription", null, prompt.text(), response);
        return response != null ? response.trim() : "";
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

package com.tencent.supersonic.headless.server.utils;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.Field;
import com.tencent.supersonic.headless.api.pojo.Measure;
import com.tencent.supersonic.headless.api.pojo.ModelDetail;
import com.tencent.supersonic.headless.api.pojo.request.ModelReq;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@Slf4j
public class ModelSchemaAIHelper {

    private static final String MODEL_SMART_SAVE_PROMPT = ""
            + "#Role: 你是顶尖的数据建模专家、企业指标体系架构师与数据分析师。"
            + "\n#Task: 给定待创建模型的元数据信息（包括模型名称、已有模型描述以及所有字段的英文名、字段类型、语义类型、扩展配置、快速创建信息），请全面理解模型所承载的业务背景，并为模型及各个指标、维度自动生成高质量的元数据。"
            + "\n#Input Metadata:"
            + "\n- 模型名称: {{modelName}}"
            + "\n- 当前模型描述: {{modelDesc}}"
            + "\n- 字段列表:"
            + "\n{{fieldsJson}}"
            + "\n#Requirements:"
            + "\n1. 【模型描述与别名 (modelDescription / alias)】: 结合模型名称和所有字段，生成一段全面严谨的业务模型描述，说明该模型记录的核心实体、数据主题、统计粒度与典型业务应用场景；同时输出 2~4 个贴合业务人员日常提问的模型中文同义词或简称作为别名 (alias)；若当前已有描述，可在此基础上优化润色；"
            + "\n2. 【指标口径与别名 (metrics)】: 针对快速创建为指标的字段（或属于度量的字段），生成："
            + "\n   - description (业务口径): 说明该指标的具体计算方式、度量聚合口径、统计单位与业务解释，格式专业规范；"
            + "\n   - alias (别名): 输出 2~4 个贴合业务人员日常口语提问的指标中文简称或同义词（如 [\"车辆总数\", \"车辆数\"]）；"
            + "\n3. 【维度描述与别名 (dimensions)】: 针对快速创建为维度的字段（或属于维度的字段），生成："
            + "\n   - description (维度描述): 明确该维度的业务属性、取值范围以及在报表分析或过滤下钻中的作用；"
            + "\n   - alias (别名): 输出 2~4 个业务人员常用的同义词或简称（如 [\"车型\", \"车辆类别\"]）；"
            + "\n4. 【输出格式】: 必须输出纯 JSON，严禁输出任何 markdown 标记（不要包含 ```json）、解释说明或无意义字符。JSON 结构如下："
            + "\n{"
            + "\n  \"modelDescription\": \"...模型描述正文...\","
            + "\n  \"alias\": [\"模型别名1\", \"模型别名2\"],"
            + "\n  \"metrics\": ["
            + "\n    {\"bizName\": \"字段英文名\", \"name\": \"指标名称\", \"description\": \"业务口径\", \"alias\": [\"别名1\", \"别名2\"]}"
            + "\n  ],"
            + "\n  \"dimensions\": ["
            + "\n    {\"bizName\": \"字段英文名\", \"name\": \"维度名称\", \"description\": \"维度描述\", \"alias\": [\"别名1\", \"别名2\"]}"
            + "\n  ]"
            + "\n}";

    public void enrichModelReqByAI(ModelReq modelReq) {
        if (modelReq == null || modelReq.getModelDetail() == null) {
            return;
        }
        ModelDetail modelDetail = modelReq.getModelDetail();

        // 收集待生成的指标和维度字段信息
        List<Map<String, Object>> fieldInfoList = new ArrayList<>();
        Map<String, String> fieldDataTypeMap = new HashMap<>();
        if (CollectionUtils.isNotEmpty(modelDetail.getFields())) {
            for (Field f : modelDetail.getFields()) {
                if (f != null && StringUtils.isNotBlank(f.getFieldName())) {
                    fieldDataTypeMap.put(f.getFieldName(), f.getDataType());
                }
            }
        }

        if (CollectionUtils.isNotEmpty(modelDetail.getMeasures())) {
            for (Measure m : modelDetail.getMeasures()) {
                if (m == null || StringUtils.isBlank(m.getBizName())) {
                    continue;
                }
                Map<String, Object> f = new HashMap<>();
                f.put("bizName", m.getBizName());
                f.put("name", StringUtils.isNotBlank(m.getName()) ? m.getName() : m.getBizName());
                f.put("semanticType", "MEASURE/METRIC");
                f.put("dataType", fieldDataTypeMap.getOrDefault(m.getBizName(), ""));
                f.put("agg", m.getAgg());
                f.put("isCreateMetric", m.getIsCreateMetric());
                fieldInfoList.add(f);
            }
        }

        if (CollectionUtils.isNotEmpty(modelDetail.getDimensions())) {
            for (Dimension d : modelDetail.getDimensions()) {
                if (d == null || StringUtils.isBlank(d.getBizName())) {
                    continue;
                }
                Map<String, Object> f = new HashMap<>();
                f.put("bizName", d.getBizName());
                f.put("name", StringUtils.isNotBlank(d.getName()) ? d.getName() : d.getBizName());
                f.put("semanticType", d.getType() != null ? d.getType().name() : "DIMENSION");
                f.put("dataType", StringUtils.isNotBlank(d.getDataType()) ? d.getDataType()
                        : fieldDataTypeMap.getOrDefault(d.getBizName(), ""));
                f.put("dateFormat", d.getDateFormat());
                f.put("isCreateDimension", d.getIsCreateDimension());
                fieldInfoList.add(f);
            }
        }

        if (fieldInfoList.isEmpty()) {
            log.warn("No fields available in modelDetail to enrich by AI.");
            return;
        }

        Map<String, Object> params = new HashMap<>();
        params.put("modelName", StringUtils.defaultString(modelReq.getName(), ""));
        params.put("modelDesc", StringUtils.defaultString(modelReq.getDescription(), ""));
        params.put("fieldsJson", JSON.toJSONString(fieldInfoList));

        Prompt prompt = PromptTemplate.from(MODEL_SMART_SAVE_PROMPT).apply(params);
        ChatLanguageModel chatLanguageModel = ModelProvider.getChatModel();
        if (chatLanguageModel == null) {
            log.warn("ChatLanguageModel is null in ModelProvider, skip AI enrichment.");
            return;
        }

        Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage("p*"));
        if (response == null || response.content() == null) {
            log.warn("Empty response from ChatLanguageModel.");
            return;
        }

        String resultText = response.content().text();
        log.info("ModelSchemaAIHelper AI response: {}", resultText);

        try {
            String cleanJson = resultText.trim();
            if (cleanJson.startsWith("```json")) {
                cleanJson = cleanJson.substring(7);
            } else if (cleanJson.startsWith("```")) {
                cleanJson = cleanJson.substring(3);
            }
            if (cleanJson.endsWith("```")) {
                cleanJson = cleanJson.substring(0, cleanJson.length() - 3);
            }
            JSONObject jsonObj = JSON.parseObject(cleanJson.trim());

            // 1. 回填模型描述与别名
            String modelDesc = jsonObj.getString("modelDescription");
            if (StringUtils.isNotBlank(modelDesc)
                    && !isManuallyCorrected(modelReq.getExt(), ManualCorrectionKeys.DESCRIPTION)) {
                modelReq.setDescription(modelDesc);
            }
            JSONArray modelAliasArr = jsonObj.getJSONArray("alias");
            if (modelAliasArr == null || modelAliasArr.isEmpty()) {
                modelAliasArr = jsonObj.getJSONArray("modelAlias");
            }
            if (modelAliasArr != null && !modelAliasArr.isEmpty()
                    && !isManuallyCorrected(modelReq.getExt(), ManualCorrectionKeys.ALIAS)) {
                if (StringUtils.isBlank(modelReq.getAlias())) {
                    modelReq.setAlias(String.join(",", modelAliasArr.toJavaList(String.class)));
                }
            }

            // 2. 回填指标业务口径与别名
            JSONArray metricsArr = jsonObj.getJSONArray("metrics");
            if (metricsArr != null && CollectionUtils.isNotEmpty(modelDetail.getMeasures())) {
                Map<String, JSONObject> metricMap = new HashMap<>();
                for (int i = 0; i < metricsArr.size(); i++) {
                    JSONObject item = metricsArr.getJSONObject(i);
                    if (item != null && item.getString("bizName") != null) {
                        metricMap.put(item.getString("bizName"), item);
                    }
                }
                for (Measure m : modelDetail.getMeasures()) {
                    JSONObject item = metricMap.get(m.getBizName());
                    if (item != null) {
                        String desc = item.getString("description");
                        if (StringUtils.isNotBlank(desc)) {
                            m.setDescription(desc);
                        }
                        JSONArray aliasArr = item.getJSONArray("alias");
                        if (aliasArr != null && !aliasArr.isEmpty()) {
                            m.setAlias(String.join(",", aliasArr.toJavaList(String.class)));
                        }
                    }
                }
            }

            // 3. 回填维度描述与别名
            JSONArray dimensionsArr = jsonObj.getJSONArray("dimensions");
            if (dimensionsArr != null && CollectionUtils.isNotEmpty(modelDetail.getDimensions())) {
                Map<String, JSONObject> dimMap = new HashMap<>();
                for (int i = 0; i < dimensionsArr.size(); i++) {
                    JSONObject item = dimensionsArr.getJSONObject(i);
                    if (item != null && item.getString("bizName") != null) {
                        dimMap.put(item.getString("bizName"), item);
                    }
                }
                for (Dimension d : modelDetail.getDimensions()) {
                    JSONObject item = dimMap.get(d.getBizName());
                    if (item != null) {
                        String desc = item.getString("description");
                        if (StringUtils.isNotBlank(desc)) {
                            d.setDescription(desc);
                        }
                        JSONArray aliasArr = item.getJSONArray("alias");
                        if (aliasArr != null && !aliasArr.isEmpty()) {
                            d.setAlias(String.join(",", aliasArr.toJavaList(String.class)));
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse AI schema response: {}", resultText, e);
        }
    }

    private boolean isManuallyCorrected(Map<String, Object> ext, String field) {
        return ext != null && Boolean.parseBoolean(String.valueOf(ext.get(field)));
    }
}

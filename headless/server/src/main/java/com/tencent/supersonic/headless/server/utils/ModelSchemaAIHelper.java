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
import com.tencent.supersonic.common.prompt.PromptRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@Slf4j
public class ModelSchemaAIHelper {

    public static final String PROMPT_MODEL_SMART_SAVE = "MODEL_SMART_SAVE";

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

        Prompt prompt = PromptRegistry.getInstance()
                .render(PROMPT_MODEL_SMART_SAVE, params)
                .toLangChainPrompt();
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

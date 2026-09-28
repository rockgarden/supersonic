package com.tencent.supersonic.headless.chat.mapper;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.knowledge.MetaEmbeddingService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.provider.ModelProvider;
import dev.langchain4j.store.embedding.Retrieval;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.stream.Collectors;

/**
 * AgentDataSetMapper uses an LLM Agent to match datasets in two steps:
 * 1. First, match candidate datasets based on user query (with scores)
 * 2. If multiple datasets score close, drill into their metrics/dimensions to determine the best match
 */
@Slf4j
public class AgentDataSetMapper extends BaseMapper {

    private static final String DATASET_MATCH_PROMPT = ""
            + "#Role: You are a professional data analyst."
            + "\n#Task: Given a user query and a list of available datasets, "
            + "select the most relevant datasets that the user is asking about."
            + "\n#Rules:"
            + "1. Analyze the user query carefully and understand what data they need."
            + "2. Select datasets whose description, name or content matches the user query."
            + "3. If multiple datasets could match, select the top 4 most relevant ones."
            + "4. Output as a JSON array of objects with fields: dataSetId, dataSetName, score (0~100), reason."
            + "5. Score should reflect how well the dataset matches the query (100 = perfect match)."
            + "6. Return JSON content directly without markdown formatting."
            + "7. You must always select at least one dataset, never return an empty array."
            + "\n#Available Datasets:\n{{datasets}}"
            + "\n#User Query: {{query}}"
            + "\n#Output:";

    private static final String METRIC_DIMENSION_MATCH_PROMPT = ""
            + "#Role: You are a professional data analyst."
            + "\n#Task: Given a user query and a dataset with its metrics and dimensions, "
            + "return ALL metrics and dimensions relevant to the user query "
            + "with their match similarity scores."
            + "\n#Rules:"
            + "1. Analyze the user query, consider synonyms and related concepts."
            + "2. For each metric/dimension, assign a similarity score between 0.0 and 1.0."
            + "3. Include ALL elements with similarity > 0.9 (be generous, include partial matches)."
            + "4. Output as a JSON object:"
            + "   {\"metrics\":[{\"id\":123,\"similarity\":0.95},...],"
            + "    \"dimensions\":[{\"id\":456,\"similarity\":0.92},...]}"
            + "5. If none match, output empty arrays."
            + "6. Return JSON content directly without markdown formatting."
            + "\n#Dataset: {{dataset}}"
            + "\n#User Query: {{query}}"
            + "\n#Output:";

    private static final String REFINE_DATASET_PROMPT = ""
            + "#Role: You are a professional data analyst."
            + "\n#Task: Based on the user query, determine which dataset is the BEST match "
            + "by analyzing their metrics and dimensions."
            + "\n#Rules:"
            + "1. Output only the dataSetId of the best-matching dataset."
            + "2. Return as a number, no other text."
            + "\n#Candidates: {{candidates}}"
            + "\n#User Query: {{query}}"
            + "\n#Output:";

    @Override
    public boolean accept(ChatQueryContext chatQueryContext) {
        return chatQueryContext.isAgentEnabled();
    }

    @Override
    public void doMap(ChatQueryContext chatQueryContext) {
        String queryText = chatQueryContext.getRequest().getQueryText();
        if (StringUtils.isBlank(queryText)) {
            return;
        }

        SemanticSchema semanticSchema = chatQueryContext.getSemanticSchema();
        if (semanticSchema == null) {
            return;
        }

        // Step 1: Use LLM to match datasets
        List<DataSetCandidate> candidates = matchDataSets(queryText, semanticSchema);
        if (CollectionUtils.isEmpty(candidates)) {
            log.warn("No datasets matched by Agent for query: {}", queryText);
            return;
        }
        log.info("Agent matched datasets: {}", candidates);

        // Step 2: Process each candidate dataset
        for (DataSetCandidate candidate : candidates) {
            Long dataSetId = candidate.getDataSetId();
            double datasetSimilarity = candidate.getScore() / 100.0;

            // Add the dataset itself as a matched element
            SchemaElement dataSetElement = semanticSchema.getDataSet(dataSetId);
            if (dataSetElement != null) {
                addToSchemaMap(chatQueryContext.getMapInfo(), dataSetId,
                        SchemaElementMatch.builder()
                                .element(dataSetElement)
                                .word(dataSetElement.getName())
                                .detectWord(dataSetElement.getName())
                                .similarity(datasetSimilarity)
                                .llmMatched(true)
                                .build());
            }

            // Step 3: Match metrics and dimensions within this dataset
            DataSetSchema dataSetSchema = semanticSchema.getDataSetSchema(dataSetId);
            if (dataSetSchema == null) {
                continue;
            }
            matchMetricsAndDimensionsAll(queryText, dataSetSchema, dataSetId,
                    chatQueryContext.getMapInfo());
        }

        // Step 4: Keep only the best dataset, remove others from mapInfo and semanticSchema
        if (candidates.size() > 1) {
            Long bestDataSetId = refineBestDataset(candidates, queryText, semanticSchema);
           // log.warn("LLM semanticSchema: {}",JSONObject.toJSONString(semanticSchema));

            if (bestDataSetId == null) {
                bestDataSetId = candidates.get(0).getDataSetId();
                log.warn("LLM refine failed, fallback to top1: {}", bestDataSetId);
            }

            // Boost the best dataset
            boostBestDataset(bestDataSetId, chatQueryContext.getMapInfo());

            // Remove other datasets from mapInfo
            Set<Long> toRemove = new HashSet<>(
                    chatQueryContext.getMapInfo().getMatchedDataSetInfos());
            toRemove.remove(bestDataSetId);
            for (Long removeId : toRemove) {
                chatQueryContext.getMapInfo().getDataSetElementMatches().remove(removeId);
            }

            // Remove other datasets from semanticSchema
            Set<Long> allDataSetIds = new HashSet<>(semanticSchema.getDataSetSchemaMap().keySet());
            for (Long dsId : allDataSetIds) {
                if (!dsId.equals(bestDataSetId)) {
                    semanticSchema.removeDataSetSchema(dsId);
                }
            }
            log.info("Agent kept only dataset: {}", bestDataSetId);
        }
        log.info("Agent mapper completed, matched dataSets: {}",
                chatQueryContext.getMapInfo().getMatchedDataSetInfos());
    }

    // ==================== Step 1: Match datasets ====================

    private List<DataSetCandidate> matchDataSets(String queryText, SemanticSchema semanticSchema) {
        try {
            List<SchemaElement> allDataSets = semanticSchema.getDataSets();
            if (CollectionUtils.isEmpty(allDataSets)) {
                return Collections.emptyList();
            }

            StringBuilder datasetInfo = buildDatasetInfo(allDataSets, semanticSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("datasets", datasetInfo.toString());
            variable.put("query", queryText);

            String response = callLLM(DATASET_MATCH_PROMPT, variable);
            if (StringUtils.isBlank(response)) {
                return Collections.emptyList();
            }

            JSONArray jsonArray = JSON.parseArray(response);
            List<DataSetCandidate> candidates = new ArrayList<>();
            for (int i = 0; i < jsonArray.size(); i++) {
                JSONObject obj = jsonArray.getJSONObject(i);
                DataSetCandidate candidate = new DataSetCandidate();
                candidate.setDataSetId(obj.getLong("dataSetId"));
                candidate.setDataSetName(obj.getString("dataSetName"));
                candidate.setScore(obj.getDoubleValue("score"));
                candidate.setReason(obj.getString("reason"));
                candidates.add(candidate);
            }
            candidates.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));
            return candidates;

        } catch (Exception e) {
            log.error("Error matching datasets with Agent", e);
            return Collections.emptyList();
        }
    }

    private StringBuilder buildDatasetInfo(List<SchemaElement> allDataSets,
                                           SemanticSchema semanticSchema) {
        StringBuilder datasetInfo = new StringBuilder();
        for (SchemaElement ds : allDataSets) {
            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(ds.getDataSetId());
            datasetInfo.append("\n").append(ds.getDataSetId())
                    .append(". ").append(ds.getName())
                    .append(" (").append(ds.getBizName()).append(")");
            if (StringUtils.isNotBlank(ds.getDescription())) {
                datasetInfo.append(" - ").append(ds.getDescription());
            }
            if (dsSchema != null) {
                datasetInfo.append(" [Metrics: ")
                        .append(dsSchema.getMetrics().stream()
                                .map(SchemaElement::getName)
                                .collect(Collectors.joining(", ")))
                        .append("] [Dimensions: ")
                        .append(dsSchema.getDimensions().stream()
                                .map(SchemaElement::getName)
                                .collect(Collectors.joining(", ")))
                        .append("]");
            }
        }
        return datasetInfo;
    }

    // ==================== Step 3: Match metrics/dimensions ====================

    private void matchMetricsAndDimensions(String queryText, DataSetSchema dataSetSchema,
                                           Long dataSetId, SchemaMapInfo mapInfo) {
        try {
            StringBuilder datasetInfo = buildMetricDimensionInfo(dataSetSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("dataset", datasetInfo.toString());
            variable.put("query", queryText);

            String response = callLLM(METRIC_DIMENSION_MATCH_PROMPT, variable);
            if (StringUtils.isBlank(response)) {
                return;
            }

            JSONObject jsonResult = JSON.parseObject(response);

            JSONArray metrics = jsonResult.getJSONArray("metrics");
            if (metrics != null) {
                for (int i = 0; i < metrics.size(); i++) {
                    JSONObject metricObj = metrics.getJSONObject(i);
                    Long metricId = metricObj.getLong("id");
                    double similarity = metricObj.getDoubleValue("similarity");
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.METRIC,
                            metricId, queryText, similarity, mapInfo);
                }
            }

            JSONArray dimensions = jsonResult.getJSONArray("dimensions");
            if (dimensions != null) {
                for (int i = 0; i < dimensions.size(); i++) {
                    JSONObject dimObj = dimensions.getJSONObject(i);
                    Long dimId = dimObj.getLong("id");
                    double similarity = dimObj.getDoubleValue("similarity");
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.DIMENSION,
                            dimId, queryText, similarity, mapInfo);
                }
            }

        } catch (Exception e) {
            log.error("Error matching metrics/dimensions with Agent for dataset {}", dataSetId, e);
        }
    }

    private void matchMetricsAndDimensionsAll(String queryText, DataSetSchema dataSetSchema,
                                           Long dataSetId, SchemaMapInfo mapInfo) {
        try {
            Set<SchemaElement> metrics = dataSetSchema.getMetrics();
            if (metrics != null) {
                for (SchemaElement metric : metrics) {
                    Long metricId = metric.getId();
                    double similarity = 1;
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.METRIC,
                            metricId, queryText, similarity, mapInfo);
                }
            }

            Set<SchemaElement> dimensions = dataSetSchema.getDimensions();
            if (dimensions != null) {
                for (SchemaElement dim : dimensions) {
                    Long dimId = dim.getId();
                    double similarity = 1;
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.DIMENSION,
                            dimId, queryText, similarity, mapInfo);
                }
            }

        } catch (Exception e) {
            log.error("Error matching metrics/dimensions with Agent for dataset {}", dataSetId, e);
        }
    }

    private StringBuilder buildMetricDimensionInfo(DataSetSchema dataSetSchema) {
        StringBuilder info = new StringBuilder();
        info.append(dataSetSchema.getDataSet().getName());
        info.append("\nMetrics:");
        for (SchemaElement metric : dataSetSchema.getMetrics()) {
            info.append("\n  [").append(metric.getId()).append("] ")
                    .append(metric.getName()).append(" (").append(metric.getBizName()).append(")");
            if (StringUtils.isNotBlank(metric.getDescription())) {
                info.append(" - ").append(metric.getDescription());
            }
        }
        info.append("\nDimensions:");
        for (SchemaElement dim : dataSetSchema.getDimensions()) {
            info.append("\n  [").append(dim.getId()).append("] ")
                    .append(dim.getName()).append(" (").append(dim.getBizName()).append(")");
            if (StringUtils.isNotBlank(dim.getDescription())) {
                info.append(" - ").append(dim.getDescription());
            }
        }
        return info;
    }

    private void addElementToMap(DataSetSchema dataSetSchema, Long dataSetId,
                                 SchemaElementType elementType, Long elementId,
                                 String queryText, double similarity, SchemaMapInfo mapInfo) {
        SchemaElement element = dataSetSchema.getElement(elementType, elementId);
        if (element != null) {
            addToSchemaMap(mapInfo, dataSetId,
                    SchemaElementMatch.builder()
                            .element(element)
                            .word(element.getName())
                            .detectWord(queryText)
                            .similarity(similarity)
                            .llmMatched(true)
                            .build());
        }
    }

    // ==================== Step 4: Refine to best dataset ====================

    private Long refineBestDataset(List<DataSetCandidate> candidates, String queryText,
                                   SemanticSchema semanticSchema) {
        try {
            // 第一步：从向量库搜索匹配的维度值
            Map<Long, Integer> dataSetDimValueHits = findMatchingDimensionValues(
                    queryText, candidates, semanticSchema);

            if (!dataSetDimValueHits.isEmpty()) {
                log.info("Dimension value hits by dataSet: {}", dataSetDimValueHits);
                // 如果某数据集命中的维度值明显多于其他，直接胜出
                Long bestByDimValue = getBestByDimensionValue(dataSetDimValueHits);
                if (bestByDimValue != null) {
                    log.info("Selected dataset {} by dimension value vector match", bestByDimValue);
                    return bestByDimValue;
                }
            }



            StringBuilder candidateInfo = buildRefineInfo(candidates, semanticSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("candidates", candidateInfo.toString());
            variable.put("query", queryText);

            String response = callLLM(REFINE_DATASET_PROMPT, variable);
            log.info("Agent refine response: {}", response);

            if (StringUtils.isNotBlank(response)) {
                return Long.parseLong(response.trim());
            }
        } catch (Exception e) {
            log.error("Error refining dataset selection with Agent", e);
        }
        return null;
    }

    private StringBuilder buildRefineInfo(List<DataSetCandidate> candidates,
                                          SemanticSchema semanticSchema) {
        StringBuilder candidateInfo = new StringBuilder();
        for (DataSetCandidate candidate : candidates) {
            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(candidate.getDataSetId());
            if (dsSchema != null) {
                candidateInfo.append("\nDataSet ").append(candidate.getDataSetId())
                        .append(" (").append(candidate.getDataSetName()).append("):");
                candidateInfo.append("\n  Metrics: ").append(dsSchema.getMetrics().stream()
                        .map(m -> m.getId() + ":" + m.getName()+" ("
                                +m.getBizName()+")"+"("+m.getAlias()+")"
                                + (StringUtils.isNotBlank(m.getDescription())
                                ? "(" + m.getDescription() + ")" : ""))
                        .collect(Collectors.joining(", ")));
                candidateInfo.append("\n  Dimensions: ").append(dsSchema.getDimensions().stream()
                        .map(d -> d.getId() + ":" + d.getName()+" ("
                                +d.getBizName()+")"+"("+d.getAlias()+")"
                                + (StringUtils.isNotBlank(d.getDescription())
                                ? "(" + d.getDescription() + ")" : ""))
                        .collect(Collectors.joining(", ")));
               /* candidateInfo.append("\n  dimensionValues: ").append(dsSchema.getDimensionValues().stream()
                        .map(d -> d.getId() + ":" + d.getName()
                                + (d.getSchemaValueMaps()!=null?"("+d.getSchemaValueMaps().toString()+")":""))
                        .collect(Collectors.joining(", ")));*/
            }
        }
        return candidateInfo;
    }

    private void boostBestDataset(Long bestDataSetId, SchemaMapInfo mapInfo) {
        log.info("Agent selected best dataset: {}, boosting its similarity", bestDataSetId);

        List<SchemaElementMatch> bestMatches = mapInfo.getMatchedElements(bestDataSetId);
        if (CollectionUtils.isNotEmpty(bestMatches)) {
            List<SchemaElementMatch> boosted = bestMatches.stream()
                    .map(m -> SchemaElementMatch.builder()
                            .element(m.getElement())
                            .word(m.getWord())
                            .detectWord(m.getDetectWord())
                            .similarity(Math.min(m.getSimilarity() + 0.15, 1.0))
                            .llmMatched(true)
                            .build())
                    .collect(Collectors.toList());
            mapInfo.setMatchedElements(bestDataSetId, boosted);
        }
    }

    // ==================== LLM invocation ====================

    private String callLLM(String promptTemplate, Map<String, Object> variables) {
        Prompt prompt = PromptTemplate.from(promptTemplate).apply(variables);
        ChatLanguageModel chatLanguageModel = ModelProvider.getChatModel();
        String response = chatLanguageModel.generate(prompt.toUserMessage().singleText());
        log.debug("LLM request: {}, response: {}", prompt.text(), response);
        return response;
    }

    // ==================== Inner class ====================

    private static class DataSetCandidate {
        private Long dataSetId;
        private String dataSetName;
        private double score;
        private String reason;

        public Long getDataSetId() { return dataSetId; }
        public void setDataSetId(Long dataSetId) { this.dataSetId = dataSetId; }
        public String getDataSetName() { return dataSetName; }
        public void setDataSetName(String dataSetName) { this.dataSetName = dataSetName; }
        public double getScore() { return score; }
        public void setScore(double score) { this.score = score; }
        public String getReason() { return reason; }
        public void setReason(String reason) { this.reason = reason; }

        @Override
        public String toString() {
            return "DataSetCandidate{dataSetId=" + dataSetId
                    + ", name='" + dataSetName + '\''
                    + ", score=" + score
                    + ", reason='" + reason + '\'' + '}';
        }
    }


    /** ====== 新增：查向量库获取匹配的维度值，按数据集计数 ====== */
    private Map<Long, Integer> findMatchingDimensionValues(String queryText,
                                                           List<DataSetCandidate> candidates, SemanticSchema semanticSchema) {
        Map<Long, Integer> hits = new HashMap<>();
        try {
            MetaEmbeddingService metaEmbeddingService = ContextUtils.getBean(MetaEmbeddingService.class);
            if (metaEmbeddingService == null) {
                return hits;
            }

            List<Retrieval> matchedValues = metaEmbeddingService.searchDimensionValues(queryText, 5);
            if (CollectionUtils.isEmpty(matchedValues)) {
                return hits;
            }

            for (Retrieval retrieval : matchedValues) {
                Map<String, Object> meta = retrieval.getMetadata();
                if (meta == null) continue;

                String modelIdStr = meta.getOrDefault("modelId", "").toString()
                        .replace("_", "");
                if (StringUtils.isBlank(modelIdStr)) continue;

                Long modelId = Long.parseLong(modelIdStr);

                for (DataSetCandidate candidate : candidates) {
                    DataSetSchema dsSchema = semanticSchema.getDataSetSchema(candidate.getDataSetId());
                    if (dsSchema == null) continue;

                    boolean belongsToDataSet = dsSchema.getDimensions().stream()
                            .anyMatch(d -> Objects.equals(d.getModel(), modelId));
                    if (belongsToDataSet) {
                        hits.merge(candidate.getDataSetId(), 1, Integer::sum);
                        break;
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error searching dimension values from vector DB", e);
        }
        return hits;
    }

    /** ====== 新增：唯一领先则直接胜出 ====== */
    private Long getBestByDimensionValue(Map<Long, Integer> hits) {
        if (hits.isEmpty()) return null;

        int maxHits = hits.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (maxHits <= 0) return null;

        List<Long> topDataSets = hits.entrySet().stream()
                .filter(e -> e.getValue() == maxHits)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        // 只有唯一领先时才直接返回
        if (topDataSets.size() == 1) {
            return topDataSets.get(0);
        }
        return null; // 平局或无优势，回退 LLM
    }
}
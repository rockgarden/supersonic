package com.tencent.supersonic.headless.chat.mapper;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.knowledge.MetaEmbeddingService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.langchain4j.store.embedding.Retrieval;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * AgentDataSetMapper uses an LLM Agent to match datasets in two steps:
 * 1. First, match candidate datasets based on user query (with scores)
 * 2. If multiple datasets score close, drill into their metrics/dimensions to determine the best match
 */
@Slf4j
public class AgentDataSetMapper extends BaseMapper {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

   /* private static final String DATASET_MATCH_PROMPT = ""
            + "#Role: You are a professional data analyst."
            + "\n#Task: Given a user query and a list of available datasets, "
            + "select the most relevant datasets that the user is asking about."
            + "\n#Rules:"
            + "1. Analyze the user query carefully and understand what data they need."
            + "2. Select datasets whose description, name or content matches the user query."
            + "3. If multiple datasets could match, select the top 4 most relevant ones."
            + "4. Output as a JSON array of objects with fields: dataSetId, dataSetName, score (0~100), reason."
            + "   IMPORTANT: 'dataSetId' MUST be the numeric ID (integer number, e.g. 1) from the available datasets list, DO NOT use bizName or text."
            + "5. Score should reflect how well the dataset matches the query (100 = perfect match)."
            + "6. Return ONLY the raw JSON array without markdown formatting (do not wrap with ```json)."
            + "7. If no dataset perfectly matches the query, you MUST select the closest or most general dataset and give it an appropriate score (e.g. 50). Never return an empty array []."
            + "\n#Available Datasets:\n{{datasets}}"
            + "\n#User Query: {{query}}"
            + "\n#Output:";*/


   /* private static final String DATASET_MATCH_PROMPT = ""
            + "#Role: You are a professional data routing analyst."
            + "\n#Task: Given a user query and a list of available datasets, "
            + "select the most relevant datasets that could potentially answer or relate to the query."
            + "\n#Rules:"
            + "\n1. Analyze the core intent of the query, focusing on the target metrics (e.g. counts, amounts), entities, and business domains."
            + "\n2. Metric & Semantic Generalization:"
            + "\n   - Match datasets if their metrics match (e.g. '车辆数量' matches '公交车辆数', '营运车辆数')."
            + "\n   - Consider category hierarchy: specific categories (e.g. '公交', '大巴') belong to broader parent categories (e.g. '公路车辆', '交通运输')."
            + "\n   - Even if some filter dimensions (e.g. specific company name, department) are not explicitly mentioned in the schema, you MUST still recall datasets that have the matching core metric and domain."
            + "\n3. Select up to 4 most relevant datasets."
            + "\n4. Scoring criteria:"
            + "\n   - 80~100: Highly relevant (metrics and major dimensions match)."
            + "\n   - 50~79: Partially relevant or parent category match (e.g. core metric matches, but some filter dimensions are broad/missing)."
            + "\n   - 30~49: Weak match (same domain or general overview)."
            + "\n5. Output format: A raw JSON array of objects with fields: dataSetId, dataSetName, score (integer), reason."
            + "\n   IMPORTANT: 'dataSetId' MUST be the exact numeric ID (e.g. 21) from the available datasets list."
            + "\n6. STRICT CONSTRAINT: You MUST NEVER return an empty array `[]` or text explanation. Always pick the top closest/most relevant dataset(s)."
            + "\n7. Return ONLY the raw JSON array without markdown formatting (do not wrap with ```json)."
            + "\n#Available Datasets:\n{{datasets}}"
            + "\n#User Query: {{query}}"
            + "\n#Output:";*/

   /* private static final String DATASET_MATCH_PROMPT = ""
            + "#Role: You are a professional data routing analyst for a traffic bureau."
            + "\n#Task: Given a user query and a list of available datasets, select the most relevant datasets."
            + "\n#Rules:"
            + "\n1. Extract from the query: (a) target metric, (b) key entities/domains, (c) time/scope filters."
            + "\n2. Metric Matching Strategy (in priority order):"
            + "\n   Priority A - Direct match: query metric equals a dataset metric name or its synonym."
            + "\n     Example: '车辆数量' → matches '公交车辆数', '营运车辆数'."
            + "\n   Priority B - Domain fallback: if NO dataset has the exact metric, pick datasets in the SAME BUSINESS DOMAIN as the query."
            + "\n     Example: query='公路数量' → no dataset named '公路数量' exists → pick datasets whose domain is 公路/road, such as 公路路段明细, 桥梁设施, 隧道明细."
            + "\n     Example: query='航道统计' → no metric called '航道统计' → pick 航道态势数据集."
            + "\n   Priority C - Parent category fallback: specific → broader category."
            + "\n     Example: '公交' → domain 公路车辆 → 交通运输."
            + "\n3. Even if filter dimensions (company, department) are missing from schema, STILL include datasets that match the core metric/domain."
            + "\n4. Select up to 4 most relevant datasets. Score them:"
            + "\n   - 80~100: Direct metric match + domain match."
            + "\n   - 50~79: Domain match but metric name differs (Priority B match)."
            + "\n   - 30~49: Parent category / weak domain match."
            + "\n5. Output: raw JSON array only, fields {dataSetId (numeric), dataSetName, score (int), reason}."
            + "\n   dataSetId MUST be the exact numeric ID from the datasets list below."
            + "\n6. NEVER return empty array [] — ALWAYS pick at least 1 closest dataset by domain fallback."
            + "\n7. No markdown (no ```json wrapper), no explanation text outside the JSON."
            + "\n--- Available Datasets ---\n{{datasets}}"
            + "\n--- User Query ---\n{{query}}"
            + "\n--- Output ---";*/
   private static final String DATASET_MATCH_PROMPT = ""
           + "#Role: You are a professional data routing analyst for a traffic bureau."
           + "\n#Task: Given a user query and a list of available datasets, select ALL relevant datasets."
           + "\n#Rules:"
           + "\n1. Extract from the query: (a) target metric, (b) key entities/domains, (c) time/scope filters."
           + "\n2. Match datasets in THREE dimensions simultaneously, collect ALL candidates:"
           + "\n   (a) Direct metric match: query metric equals a dataset metric name or synonym."
           + "\n     Example: '车辆数量' → add BOTH '公交车辆数' AND '营运车辆数'."
           + "\n   (b) Same business domain: even if exact metric not found, add ALL datasets in the SAME DOMAIN."
           + "\n     Example: query='公路数量' → no dataset named '公路数量' → add 公路路段明细, 桥梁设施, 隧道明细 (all 公路 domain)."
           + "\n     Example: query='航道统计' → add 航道态势数据集 AND 航道船舶数据集 AND 航道航标数据集."
           + "\n   (c) Parent category: also add datasets from the broader parent category."
           + "\n     Example: '公交' → add domain 公路车辆 datasets + 交通运输 overview datasets."
           + "\n3. Even if filter dimensions (company, department) are missing from schema, STILL include datasets that match the core metric/domain."
           + "\n4. CRITICAL: You MUST return 2~4 datasets. Do NOT return only 1 unless there is truly only one in the entire system."
           + "\n   Return ALL datasets that are even remotely related — recall is more important than precision here."
           + "\n5. Score them:"
           + "\n   - 80~100: Direct metric match + domain match."
           + "\n   - 50~79: Domain match but metric name differs."
           + "\n   - 30~49: Parent category / weak domain match."
           + "\n6. Output: raw JSON array only, fields {dataSetId (numeric), dataSetName, score (int), reason}."
           + "\n   dataSetId MUST be the exact numeric ID from the datasets list below."
           + "\n7. NEVER return empty array []."
           + "\n8. No markdown (no ```json wrapper), no explanation text outside the JSON."
           + "\n--- Available Datasets ---\n{{datasets}}"
           + "\n--- User Query ---\n{{query}}"
           + "\n--- Output ---";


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
            + "by analyzing their metrics and dimensions and dimensionValues."
            + "\n#Rules:"
            + "1. Output only the dataSetId of the best-matching dataset."
            + "2. Return as a number, no other text."
            + "3. You MUST return a dataSetId. Never return empty or null."
            + "4. If no dataset is a perfect match, return the datasetId of the dataset that is most relevant among the candidates."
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
        List<DataSetCandidate> candidates = matchDataSets(queryText, semanticSchema, chatQueryContext);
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
            matchExplicitMetricsAndDimensions(queryText, dataSetSchema, dataSetId,
                    chatQueryContext.getMapInfo());
        }

        if (chatQueryContext.getRequest().isPreserveDataSetCandidates()) {
            List<DataSetCandidateInfo> candidateSnapshots = candidates.stream()
                    .filter(Objects::nonNull)
                    .filter(candidate -> candidate.getDataSetId() != null)
                    .map(candidate -> {
                        DataSetSchema dataSetSchema =
                                semanticSchema.getDataSetSchema(candidate.getDataSetId());
                        if (dataSetSchema == null || dataSetSchema.getDataSet() == null) {
                            return null;
                        }
                        DataSetCandidateInfo snapshot = new DataSetCandidateInfo();
                        snapshot.setDataSetId(candidate.getDataSetId());
                        snapshot.setDataSetName(candidate.getDataSetName());
                        snapshot.setScore(candidate.getScore());
                        snapshot.setDataSetSchema(dataSetSchema);
                        List<SchemaElementMatch> matches = chatQueryContext.getMapInfo()
                                .getMatchedElements(candidate.getDataSetId());
                        snapshot.setElementMatches(matches == null
                                ? new ArrayList<>() : new ArrayList<>(matches));
                        return snapshot;
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
            chatQueryContext.setDataSetCandidates(candidateSnapshots);
        }

        // Step 4: Keep only the best dataset for normal parsing.
        // When decomposition is enabled, preserve every candidate for the decomposition parser.
        Long hitDataSetId;
        if (chatQueryContext.getRequest().isPreserveDataSetCandidates()) {
            hitDataSetId = candidates.get(0).getDataSetId();
            Set<Long> candidateIds = candidates.stream()
                    .map(DataSetCandidate::getDataSetId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            chatQueryContext.setAgentSelectedDataSetIds(candidateIds);
            log.info("Agent preserved all {} datasets for QUERY_DECOMPOSE", candidateIds.size());
        } else if (candidates.size() > 1) {
            Long bestDataSetId = refineBestDataset(candidates, queryText, semanticSchema,
                    chatQueryContext);
           // log.warn("LLM semanticSchema: {}",JSONObject.toJSONString(semanticSchema));

            if (bestDataSetId == null) {
                bestDataSetId = candidates.get(0).getDataSetId();
                log.warn("LLM refine failed, fallback to top1: {}", bestDataSetId);
            }
            hitDataSetId = bestDataSetId;

            // Boost the best dataset
            boostBestDataset(bestDataSetId, chatQueryContext.getMapInfo());

            // Remove other datasets from mapInfo
            Set<Long> toRemove = new HashSet<>(
                    chatQueryContext.getMapInfo().getMatchedDataSetInfos());
            toRemove.remove(bestDataSetId);
            for (Long removeId : toRemove) {
                chatQueryContext.getMapInfo().getDataSetElementMatches().remove(removeId);
            }
            // ★ 关键：写入 ChatQueryContext，让下游 HeuristicDataSetResolver 直接使用
            chatQueryContext.setAgentSelectedDataSetIds(Collections.singleton(bestDataSetId));

            log.info("Agent kept only dataset in mapInfo: {}", bestDataSetId);
        } else {
            // ★ 候选只有 1 个时，也要记录，避免漏掉
            hitDataSetId = candidates.get(0).getDataSetId();
            chatQueryContext.setAgentSelectedDataSetIds(
                    Collections.singleton(hitDataSetId));
            log.info("Agent selected single dataset (no refine needed): {}", hitDataSetId);
        }

        // Step 5: 获取命中数据集以及与命中数据集分数相差10%以内的数据集（仅保留指标、维度、维度值及数据集基础信息）
        if (CollectionUtils.isNotEmpty(candidates)) {
            final Long targetHitId = hitDataSetId;
            DataSetCandidate hitCandidate = candidates.stream()
                    .filter(c -> Objects.equals(c.getDataSetId(), targetHitId))
                    .findFirst()
                    .orElse(null);
            final double hitScore = hitCandidate != null ? hitCandidate.getScore() : 0.0;

            Set<Long> seenIds = new HashSet<>();
            List<DataSetSchema> similarDataSets = candidates.stream()
                    .filter(c -> {
                        if (c == null || c.getDataSetId() == null) {
                            return false;
                        }
                        if (Objects.equals(c.getDataSetId(), targetHitId)) {
                            return true;
                        }
                        if (hitScore > 0) {
                            double diffRatio = Math.abs(c.getScore() - hitScore) / hitScore;
                            return diffRatio <= 0.10 + 1e-6;
                        } else {
                            return Math.abs(c.getScore() - hitScore) <= 1e-6;
                        }
                    })
                    .filter(c -> seenIds.add(c.getDataSetId()))
                    .sorted((a, b) -> {
                        if (Objects.equals(a.getDataSetId(), targetHitId)) {
                            return -1;
                        }
                        if (Objects.equals(b.getDataSetId(), targetHitId)) {
                            return 1;
                        }
                        return Double.compare(b.getScore(), a.getScore());
                    })
                    .map(c -> {
                        DataSetSchema originSchema = semanticSchema.getDataSetSchema(c.getDataSetId());
                        DataSetSchema filteredSchema = new DataSetSchema();
                        if (originSchema != null) {
                            filteredSchema.setDataSet(originSchema.getDataSet());
                            filteredSchema.setMetrics(originSchema.getMetrics());
                            filteredSchema.setDimensions(originSchema.getDimensions());
                            filteredSchema.setDimensionValues(originSchema.getDimensionValues());
                        } else {
                            SchemaElement ds = semanticSchema.getDataSet(c.getDataSetId());
                            if (ds == null) {
                                ds = SchemaElement.builder()
                                        .dataSetId(c.getDataSetId())
                                        .name(c.getDataSetName())
                                        .build();
                                ds.setId(c.getDataSetId());
                            }
                            filteredSchema.setDataSet(ds);
                        }
                        filteredSchema.setTags(null);
                        filteredSchema.setTerms(null);
                        filteredSchema.setQueryConfig(null);
                        filteredSchema.setDatabaseType(null);
                        filteredSchema.setDatabaseVersion(null);
                        return filteredSchema;
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());

            // 若候选列表中未包含命中的数据集，则兜底将其加到首位
            boolean containsHit = similarDataSets.stream()
                    .anyMatch(s -> s.getDataSet() != null && Objects.equals(s.getDataSet().getDataSetId(), targetHitId));
            if (!containsHit && targetHitId != null) {
                DataSetSchema hitSchema = semanticSchema.getDataSetSchema(targetHitId);
                DataSetSchema filteredHitSchema = new DataSetSchema();
                if (hitSchema != null) {
                    filteredHitSchema.setDataSet(hitSchema.getDataSet());
                    filteredHitSchema.setMetrics(hitSchema.getMetrics());
                    filteredHitSchema.setDimensions(hitSchema.getDimensions());
                    filteredHitSchema.setDimensionValues(hitSchema.getDimensionValues());
                } else {
                    SchemaElement ds = semanticSchema.getDataSet(targetHitId);
                    filteredHitSchema.setDataSet(ds);
                }
                similarDataSets.add(0, filteredHitSchema);
            }

            chatQueryContext.setSimilarDataSets(similarDataSets);
            log.info("AgentDataSetMapper hit dataset and similar datasets (within 10% diff): {}",
                    similarDataSets.stream()
                            .map(s -> s.getDataSet() != null ? s.getDataSet().getName() : "")
                            .collect(Collectors.toList()));
        }

        log.info("Agent mapper completed, matched dataSets: {}",
                chatQueryContext.getMapInfo().getMatchedDataSetInfos());
    }

    // ==================== Step 1: Match datasets ====================

    private List<DataSetCandidate> matchDataSets(String queryText, SemanticSchema semanticSchema,
            ChatQueryContext context) {
        List<SchemaElement> allDataSets = null;
        try {
            allDataSets = semanticSchema.getDataSets();
            if (CollectionUtils.isEmpty(allDataSets)) {
                log.warn("No available datasets found in semanticSchema for query: {}", queryText);
                return Collections.emptyList();
            }

            StringBuilder datasetInfo = buildDatasetInfo(allDataSets, semanticSchema);
            Map<String, Object> variable = new HashMap<>();
            variable.put("datasets", datasetInfo.toString());
            variable.put("query", queryText);

            String response = callLLM(DATASET_MATCH_PROMPT, variable, context);
            List<DataSetCandidate> candidates = new ArrayList<>();

            if (StringUtils.isNotBlank(response)) {
                String cleanJson = extractJsonArrayString(response);
                JSONArray jsonArray = null;
                try {
                    jsonArray = JSON.parseArray(cleanJson);
                } catch (Exception parseArrEx) {
                    try {
                        JSONObject obj = JSON.parseObject(cleanJson);
                        for (String key : obj.keySet()) {
                            if (obj.get(key) instanceof JSONArray) {
                                jsonArray = obj.getJSONArray(key);
                                break;
                            }
                        }
                    } catch (Exception parseObjEx) {
                        log.warn("Failed to parse LLM response as JSON array or object: {}", response);
                    }
                }

                if (jsonArray != null) {
                    for (int i = 0; i < jsonArray.size(); i++) {
                        try {
                            JSONObject obj = jsonArray.getJSONObject(i);
                            if (obj == null) {
                                continue;
                            }
                            Long dataSetId = resolveDataSetId(obj, allDataSets);
                            if (dataSetId == null) {
                                log.warn("Could not resolve dataSetId from LLM candidate: {}", obj);
                                continue;
                            }
                            DataSetCandidate candidate = new DataSetCandidate();
                            candidate.setDataSetId(dataSetId);
                            String dataSetName = obj.getString("dataSetName");
                            if (StringUtils.isBlank(dataSetName)) {
                                SchemaElement matchedDs = semanticSchema.getDataSet(dataSetId);
                                dataSetName = matchedDs != null ? matchedDs.getName() : "";
                            }
                            candidate.setDataSetName(dataSetName);
                            candidate.setScore(obj.getDoubleValue("score"));
                            candidate.setReason(obj.getString("reason"));
                            candidates.add(candidate);
                        } catch (Exception itemEx) {
                            log.warn("Error parsing dataset candidate item", itemEx);
                        }
                    }
                }
            }

            // 如果 LLM 匹配为空或解析失败，代码层强制使用可用数据集中的第 1 个作为兜底，避免全流程中断
            if (CollectionUtils.isEmpty(candidates) && CollectionUtils.isNotEmpty(allDataSets)) {
                log.warn("LLM matched no datasets for query: '{}', applying code-level fallback to top-1 dataset", queryText);
                SchemaElement fallbackDs = allDataSets.get(0);
                DataSetCandidate fallback = new DataSetCandidate();
                fallback.setDataSetId(fallbackDs.getDataSetId());
                fallback.setDataSetName(fallbackDs.getName());
                fallback.setScore(50.0);
                fallback.setReason("Code-level fallback to default available dataset");
                candidates.add(fallback);
            }

            candidates.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));
            return candidates;

        } catch (Exception e) {
            log.error("Error matching datasets with Agent", e);
            if (CollectionUtils.isNotEmpty(allDataSets)) {
                log.warn("Applying code-level fallback to top-1 dataset after exception");
                SchemaElement fallbackDs = allDataSets.get(0);
                DataSetCandidate fallback = new DataSetCandidate();
                fallback.setDataSetId(fallbackDs.getDataSetId());
                fallback.setDataSetName(fallbackDs.getName());
                fallback.setScore(50.0);
                fallback.setReason("Exception fallback to default available dataset");
                return Collections.singletonList(fallback);
            }
            return Collections.emptyList();
        }
    }

    private Long resolveDataSetId(JSONObject obj, List<SchemaElement> allDataSets) {
        if (obj == null) {
            return null;
        }
        for (String key : new String[]{"dataSetId", "datasetId", "id"}) {
            Object val = obj.get(key);
            if (val instanceof Number) {
                return ((Number) val).longValue();
            }
            if (val instanceof String) {
                String str = ((String) val).trim();
                if (StringUtils.isNumeric(str)) {
                    try {
                        return Long.parseLong(str);
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        String idStr = obj.getString("dataSetId");
        if (StringUtils.isBlank(idStr)) {
            idStr = obj.getString("datasetId");
        }
        if (StringUtils.isBlank(idStr)) {
            idStr = obj.getString("id");
        }
        String nameStr = obj.getString("dataSetName");
        if (StringUtils.isBlank(nameStr)) {
            nameStr = obj.getString("name");
        }

        if (CollectionUtils.isNotEmpty(allDataSets)) {
            if (StringUtils.isNotBlank(idStr)) {
                String trimmedId = idStr.trim();
                for (SchemaElement ds : allDataSets) {
                    if (StringUtils.equalsIgnoreCase(ds.getBizName(), trimmedId)
                            || StringUtils.equalsIgnoreCase(ds.getName(), trimmedId)) {
                        return ds.getDataSetId();
                    }
                }
            }
            if (StringUtils.isNotBlank(nameStr)) {
                String trimmedName = nameStr.trim();
                for (SchemaElement ds : allDataSets) {
                    if (StringUtils.equalsIgnoreCase(ds.getName(), trimmedName)
                            || StringUtils.equalsIgnoreCase(ds.getBizName(), trimmedName)) {
                        return ds.getDataSetId();
                    }
                }
            }
        }
        return null;
    }

    private static String extractJsonArrayString(String response) {
        if (StringUtils.isBlank(response)) {
            return "";
        }
        String clean = response.trim();
        if (clean.startsWith("```json")) {
            clean = clean.substring(7);
        } else if (clean.startsWith("```JSON")) {
            clean = clean.substring(7);
        } else if (clean.startsWith("```")) {
            clean = clean.substring(3);
        }
        if (clean.endsWith("```")) {
            clean = clean.substring(0, clean.length() - 3);
        }
        clean = clean.trim();
        int start = clean.indexOf('[');
        int end = clean.lastIndexOf(']');
        if (start != -1 && end != -1 && end > start) {
            return clean.substring(start, end + 1);
        }
        return clean;
    }

   /* private StringBuilder buildDatasetInfo(List<SchemaElement> allDataSets,
                                           SemanticSchema semanticSchema) {
        StringBuilder datasetInfo = new StringBuilder();
        for (SchemaElement ds : allDataSets) {
            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(ds.getDataSetId());
            datasetInfo.append("\n- DataSet ID: ").append(ds.getDataSetId())
                    .append(", Name: ").append(ds.getName())
                    .append(" (bizName: ").append(ds.getBizName()).append(")");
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
    }*/

    private StringBuilder buildDatasetInfo(List<SchemaElement> allDataSets,
                                           SemanticSchema semanticSchema) {
        StringBuilder datasetInfo = new StringBuilder();
        for (SchemaElement ds : allDataSets) {
            datasetInfo.append("\n")
                    .append("DataSet #").append(ds.getDataSetId()).append("\n")
                    .append("  Name: ").append(ds.getName())
                    .append(" (bizName: ").append(ds.getBizName()).append(")\n");

            if (StringUtils.isNotBlank(ds.getDescription())) {
                datasetInfo.append("  Description: ").append(ds.getDescription()).append("\n");
            }

            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(ds.getDataSetId());
            if (dsSchema == null) {
                datasetInfo.append("  Metrics: (unknown, schema not loaded)\n")
                        .append("  Dimensions: (unknown, schema not loaded)\n");
                log.warn("DataSetSchema is null for dataSetId={}", ds.getDataSetId());
            } else {
                String metrics = dsSchema.getMetrics().stream()
                        .map(SchemaElement::getName)
                        .collect(Collectors.joining(", "));
                String dimensions = dsSchema.getDimensions().stream()
                        .map(SchemaElement::getName)
                        .collect(Collectors.joining(", "));
                if (StringUtils.isBlank(metrics)) {
                    metrics = "(none)";
                    log.warn("No metrics for dataSetId={}", ds.getDataSetId());
                }
                if (StringUtils.isBlank(dimensions)) {
                    dimensions = "(none)";
                    log.warn("No dimensions for dataSetId={}", ds.getDataSetId());
                }
                datasetInfo.append("  Metrics: ").append(metrics).append("\n")
                        .append("  Dimensions: ").append(dimensions).append("\n");
            }
        }
        return datasetInfo;
    }

    // ==================== Step 3: Match metrics/dimensions ====================

    private void matchMetricsAndDimensions(String queryText, DataSetSchema dataSetSchema,
            Long dataSetId, SchemaMapInfo mapInfo, ChatQueryContext context) {
        try {
            StringBuilder datasetInfo = buildMetricDimensionInfo(dataSetSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("dataset", datasetInfo.toString());
            variable.put("query", queryText);

            String response = callLLM(METRIC_DIMENSION_MATCH_PROMPT, variable, context);
            if (StringUtils.isBlank(response)) {
                return;
            }

            JSONObject jsonResult = JSON.parseObject(response);

            JSONArray metrics = jsonResult.getJSONArray("metrics");
            if (metrics != null) {
                for (int i = 0; i < metrics.size(); i++) {
                    JSONObject metricObj = metrics.getJSONObject(i);
                    Long metricId = resolveElementId(metricObj, dataSetSchema.getMetrics());
                    if (metricId == null) {
                        continue;
                    }
                    double similarity = metricObj.getDoubleValue("similarity");
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.METRIC,
                            metricId, queryText, similarity, mapInfo);
                }
            }

            JSONArray dimensions = jsonResult.getJSONArray("dimensions");
            if (dimensions != null) {
                for (int i = 0; i < dimensions.size(); i++) {
                    JSONObject dimObj = dimensions.getJSONObject(i);
                    Long dimId = resolveElementId(dimObj, dataSetSchema.getDimensions());
                    if (dimId == null) {
                        continue;
                    }
                    double similarity = dimObj.getDoubleValue("similarity");
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.DIMENSION,
                            dimId, queryText, similarity, mapInfo);
                }
            }

        } catch (Exception e) {
            log.error("Error matching metrics/dimensions with Agent for dataset {}", dataSetId, e);
        }
    }

    void matchExplicitMetricsAndDimensions(String queryText, DataSetSchema dataSetSchema,
            Long dataSetId, SchemaMapInfo mapInfo) {
        addExplicitMatches(queryText, dataSetSchema.getMetrics(), dataSetId, mapInfo);
        addExplicitMatches(queryText, dataSetSchema.getDimensions(), dataSetId, mapInfo);
    }

    private void addExplicitMatches(String queryText, Set<SchemaElement> elements,
            Long dataSetId, SchemaMapInfo mapInfo) {
        if (elements == null) {
            return;
        }
        for (SchemaElement element : elements) {
            if (element == null) {
                continue;
            }
            List<String> names = new ArrayList<>();
            names.add(element.getName());
            names.add(element.getBizName());
            if (element.getAlias() != null) {
                names.addAll(element.getAlias());
            }
            String matchedName = names.stream().filter(StringUtils::isNotBlank)
                    .filter(name -> containsExplicitName(queryText, name))
                    .max(Comparator.comparingInt(String::length)).orElse(null);
            if (matchedName != null) {
                addToSchemaMap(mapInfo, dataSetId, SchemaElementMatch.builder()
                        .element(element).word(matchedName).detectWord(matchedName)
                        .similarity(1.0).llmMatched(true).build());
            }
        }
    }

    private boolean containsExplicitName(String queryText, String name) {
        if (name.matches("[A-Za-z0-9_]+")) {
            return Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(name)
                    + "(?![A-Za-z0-9_])").matcher(queryText).find();
        }
        return StringUtils.containsIgnoreCase(queryText, name);
    }

    private Long resolveElementId(JSONObject obj, Set<SchemaElement> elements) {
        if (obj == null) {
            return null;
        }
        Object idVal = obj.get("id");
        if (idVal instanceof Number) {
            return ((Number) idVal).longValue();
        }
        if (idVal instanceof String) {
            String str = ((String) idVal).trim();
            if (StringUtils.isNumeric(str)) {
                try {
                    return Long.parseLong(str);
                } catch (Exception ignored) {
                }
            }
            if (CollectionUtils.isNotEmpty(elements)) {
                for (SchemaElement elem : elements) {
                    if (StringUtils.equalsIgnoreCase(elem.getBizName(), str)
                            || StringUtils.equalsIgnoreCase(elem.getName(), str)) {
                        return elem.getId();
                    }
                }
            }
        }
        return null;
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
            SemanticSchema semanticSchema, ChatQueryContext context) {
        try {
            // 第一步：从向量库搜索匹配的维度值
           /* Map<Long, Integer> dataSetDimValueHits = findMatchingDimensionValues(
                    queryText, candidates, semanticSchema);

            if (!dataSetDimValueHits.isEmpty()) {
                log.info("Dimension value hits by dataSet: {}", dataSetDimValueHits);
                // 如果某数据集命中的维度值明显多于其他，直接胜出
                Long bestByDimValue = getBestByDimensionValue(dataSetDimValueHits);
                if (bestByDimValue != null) {
                    log.info("Selected dataset {} by dimension value vector match", bestByDimValue);
                    return bestByDimValue;
                }
            }*/



            StringBuilder candidateInfo = buildRefineInfo(candidates, semanticSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("candidates", candidateInfo.toString());
            variable.put("query", queryText);

            String response = callLLM(REFINE_DATASET_PROMPT, variable, context);
            log.info("Agent refine response: {}", response);

            if (StringUtils.isNotBlank(response)) {
                String cleanNum = response.replaceAll("[^0-9]", "").trim();
                if (StringUtils.isNotBlank(cleanNum)) {
                    return Long.parseLong(cleanNum);
                }
                String trimmed = response.trim();
                for (DataSetCandidate candidate : candidates) {
                    SchemaElement ds = semanticSchema.getDataSet(candidate.getDataSetId());
                    if (ds != null && (StringUtils.containsIgnoreCase(trimmed, ds.getBizName())
                            || StringUtils.containsIgnoreCase(trimmed, ds.getName()))) {
                        return candidate.getDataSetId();
                    }
                }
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
                candidateInfo.append("\n  dimensionValues: ").append(dsSchema.getDimensionValues().stream()
                        .map(d -> d.getId() + ":" + d.getName()
                                + (d.getSchemaValueMaps()!=null?"("+d.getSchemaValueMaps().toString()+")":""))
                        .collect(Collectors.joining(", ")));
            }
        }
        return candidateInfo;
    }

    private void boostBestDataset(Long bestDataSetId, SchemaMapInfo mapInfo) {
        log.info("Agent selected best dataset: {}, boosting its similarity", bestDataSetId);

        mapInfo.getMatchedElements(bestDataSetId).stream()
                .filter(match -> SchemaElementType.DATASET.equals(match.getElement().getType()))
                .forEach(match -> match.setSimilarity(Math.min(match.getSimilarity() + 0.15, 1.0)));
    }

    // ==================== LLM invocation ====================

    String callLLM(String promptTemplate, Map<String, Object> variables,
            ChatQueryContext context) {
        Prompt prompt = PromptTemplate.from(promptTemplate).apply(variables);
        QueryNLReq request = context.getRequest();
        ChatApp app = request.getChatAppConfig() == null ? null
                : request.getChatAppConfig().get(QueryNLReq.APP_KEY_QUERY_DECOMPOSE);
        ChatLanguageModel chatLanguageModel;
        if (request.isPreserveDataSetCandidates() || request.isDecompositionChild()
                || (app != null && app.isEnable())) {
            ChatModelConfig config = app == null ? null : app.getChatModelConfig();
            if (app == null || !app.isEnable() || app.getChatModelId() == null || config == null
                    || StringUtils.isBlank(config.getProvider())
                    || StringUtils.isBlank(config.getBaseUrl())
                    || StringUtils.isBlank(config.getModelName())
                    || config.getTimeOut() == null || config.getTimeOut() <= 0) {
                throw new IllegalStateException("Dataset mapping model configuration is incomplete");
            }
            ChatModelConfig bounded = new ChatModelConfig();
            BeanUtils.copyProperties(config, bounded);
            bounded.setTimeOut(Math.min(config.getTimeOut(), 30L));
            chatLanguageModel = ModelProvider.getChatModel(bounded);
        } else {
            chatLanguageModel = ModelProvider.getChatModel();
        }
        String response = chatLanguageModel.generate(prompt.toUserMessage().singleText());
        KeyPipelineLogUtils.logModelCall(keyPipelineLog, "AgentDataSetMapper",
                request.getQueryText(), prompt.text(), response);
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
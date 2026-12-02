package com.tencent.supersonic.headless.chat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.enums.ChatWorkflowState;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.chat.query.SemanticQuery;
import lombok.Data;

import org.apache.commons.lang3.StringUtils;

import java.io.Serializable;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Data
public class ChatQueryContext implements Serializable {

    private QueryNLReq request;
    private ParseResp parseResp;
    private Map<Long, List<Long>> modelIdToDataSetIds;
    private List<SemanticQuery> candidateQueries = new ArrayList<>();
    private SchemaMapInfo mapInfo = new SchemaMapInfo();
    private boolean isAgentEnabled;
    /**
     * AgentDataSetMapper 选出的唯一数据集（refine 后的 bestDataSetId），
     * HeuristicDataSetResolver 应优先使用此字段，不再重新打分排序。
     */
    private Set<Long> agentSelectedDataSetIds;
    /**
     * AgentDataSetMapper 选出的相似数据集列表（排除命中项后的 Top N），
     * 过滤仅保留 dataSet、metrics、dimensions、dimensionValues，
     * 供下游流程组装至 QueryResult 中返回
     */
    private List<DataSetSchema> similarDataSets = new ArrayList<>();
    @JsonIgnore
    private List<DataSetCandidateInfo> dataSetCandidates = new ArrayList<>();
    /**
     * 数据集召回是否发生失败（LLM 调用异常、输出空/非法、候选 ID 无法解析）。
     * 区分"真实无匹配（LLM 明确返回 []）"与"召回失败导致无候选"，供意图覆盖判定使用。
     */
    @JsonIgnore
    private boolean dataSetRecallFailed;
    /**
     * Agent 路由确认真实无匹配数据集（LLM 明确返回 [] 或全部真实候选分数不高于无匹配阈值，且召回未失败）。
     * 置为 true 时阻断同链路后续 Mapper 写入与下游全字段重试，交由上层分流至 OUT_OF_SCOPE 拒答。
     */
    @JsonIgnore
    private boolean noMatchingDataSet;
    @JsonIgnore
    private SemanticSchema semanticSchema;
    private ChatWorkflowState chatWorkflowState;

    public ChatQueryContext() {
        this(new QueryNLReq());
    }

    public ChatQueryContext(QueryNLReq request) {
        this.request = request;
        SemanticParseInfo parseInfo = request.getSelectedParseInfo();
        if (Objects.nonNull(parseInfo) && Objects.nonNull(parseInfo.getDataSetId())) {
            mapInfo.setMatchedElements(parseInfo.getDataSetId(), parseInfo.getElementMatches());
        }
        if (Objects.nonNull(parseInfo) && org.apache.commons.collections.CollectionUtils.isNotEmpty(parseInfo.getSimilarDataSets())) {
            this.similarDataSets = new ArrayList<>(parseInfo.getSimilarDataSets());
        }
    }

    public boolean needSQL() {
        return !request.getText2SQLType().equals(Text2SQLType.NONE);
    }

    public DataSetSchema getDataSetSchema(Long dataSetId) {
        return semanticSchema.getDataSetSchema(dataSetId);
    }

    public List<SemanticQuery> getCandidateQueries() {
        candidateQueries = candidateQueries.stream()
                .sorted(Comparator.comparing(
                        semanticQuery -> semanticQuery.getParseInfo().getScore(),
                        Comparator.reverseOrder()))
                .collect(Collectors.toList());
        return candidateQueries;
    }

    public boolean containsPartitionDimensions(Long dataSetId) {
        if (dataSetId == null) {
            return false;
        }
        SemanticSchema semanticSchema = this.getSemanticSchema();
        if (semanticSchema == null || semanticSchema.getDataSetSchemaMap() == null) {
            return false;
        }
        DataSetSchema dataSetSchema = semanticSchema.getDataSetSchemaMap().get(dataSetId);
        return dataSetSchema != null && dataSetSchema.containsPartitionDimensions();
    }

    @JsonIgnore
    private Map<Long, String> dataSetIdToLatestDataTime = new HashMap<>();

    @JsonIgnore
    private Function<Long, String> latestDataTimeProvider;

    public void setLatestDataTimeProvider(Function<Long, String> latestDataTimeProvider) {
        this.latestDataTimeProvider = latestDataTimeProvider;
    }

    public String getLatestDataTime(Long dataSetId) {
        if (dataSetId == null) {
            return null;
        }
        String latestTime = dataSetIdToLatestDataTime.get(dataSetId);
        if (StringUtils.isBlank(latestTime) && latestDataTimeProvider != null) {
            latestTime = latestDataTimeProvider.apply(dataSetId);
            if (StringUtils.isNotBlank(latestTime)) {
                dataSetIdToLatestDataTime.put(dataSetId, latestTime);
            }
        }
        return latestTime;
    }

    public void setLatestDataTime(Long dataSetId, String latestDataTime) {
        dataSetIdToLatestDataTime.put(dataSetId, latestDataTime);
    }
}

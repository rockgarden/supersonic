package com.tencent.supersonic.headless.api.pojo.response;

import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class MapResp {

    private final String queryText;
    private final SchemaMapInfo mapInfo;
    private List<DataSetCandidateInfo> dataSetCandidates = new ArrayList<>();
    /** 数据集召回是否发生失败（LLM 调用异常、输出空/非法、候选无法解析）。
     * 区分"真实无匹配（LLM 明确返回 []）"与"召回失败导致无候选"。 */
    private boolean dataSetRecallFailed;
    /** Agent 路由确认真实无匹配数据集（LLM 明确返回 [] 或全部真实候选分数不高于无匹配阈值，且召回未失败）。 */
    private boolean noMatchingDataSet;
    /** 标记本次映射是否跳过了 EmbeddingMapper（如多需求覆盖评估轻量路由），避免单步回退时误复用不完整元素匹配。 */
    private boolean lightweightRouting;

    public MapResp(String queryText, SchemaMapInfo schemaMapInfo) {
        this.queryText = queryText;
        this.mapInfo = schemaMapInfo;
    }

    public MapResp(String queryText, SchemaMapInfo schemaMapInfo,
            List<DataSetCandidateInfo> dataSetCandidates) {
        this.queryText = queryText;
        this.mapInfo = schemaMapInfo;
        if (dataSetCandidates != null) {
            this.dataSetCandidates = dataSetCandidates;
        }
    }
}

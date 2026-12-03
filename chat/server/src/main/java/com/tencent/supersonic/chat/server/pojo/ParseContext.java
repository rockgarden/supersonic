package com.tencent.supersonic.chat.server.pojo;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import lombok.Data;

import java.util.Objects;

@Data
public class ParseContext {
    private ChatParseReq request;
    private ChatParseResp response;
    private Agent agent;
    private boolean isAgentEnabled;
    private String decompositionWarning;
    /** INTENT_ANALYSIS 意图分析结果（旁路或拦截依据） */
    private IntentDecision.IntentAnalysisResult intentResult;
    /** 意图节点产出的候选映射快照（供后续 tryDecompose 复用，避免重复调用数据集召回） */
    private MapResp intentMapResp;
    /** 产出 intentMapResp 时对应的查询文本（用于校验复用一致性） */
    private String intentMapQueryText;
    /** 意图节点内部已完成多轮改写，防止已有流程重复调用 rewriteMultiTurn */
    private boolean skipRewriteMultiTurn;
    /** 前置拆解映射已确认真实无匹配（拒答关闭旁路时通知 parseAgent 跳过重复路由调用） */
    private boolean noMatchingDataSet;
    /** 前置拆解映射已命中的单数据集解析上下文（回退 parseAgent 时直接复用，避免重复路由与误拒答） */
    private SemanticParseInfo decomposeMatchedParse;

    public ParseContext(ChatParseReq request, ChatParseResp response) {
        this.request = request;
        this.response = response;
    }

    public boolean enableNL2SQL() {
        return Objects.nonNull(agent) && agent.containsDatasetTool()
                && response.getSelectedParses().size() == 0;
    }

    public boolean enableLLM() {
        return !request.isDisableLLM();
    }

    public boolean needFeedback() {
        return agent.enableFeedback() && !request.isDecompositionChild()
                && (Objects.isNull(request.getSelectedParse())
                && response.getSelectedParses().size() > 1
                && response.getSubQuestionGroups().isEmpty());
    }

    public boolean needLLMParse() {
        return enableLLM() && (Objects.nonNull(request.getSelectedParse())
                || !response.getSelectedParses().isEmpty());
    }
}

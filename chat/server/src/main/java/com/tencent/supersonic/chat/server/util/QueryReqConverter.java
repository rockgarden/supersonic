package com.tencent.supersonic.chat.server.util;

import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.common.util.BeanMapper;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import org.springframework.util.CollectionUtils;

import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

public class QueryReqConverter {

    public static QueryNLReq buildQueryNLReq(ParseContext parseContext) {
        QueryNLReq queryNLReq = new QueryNLReq();
        BeanMapper.mapper(parseContext.getRequest(), queryNLReq);
        queryNLReq.setText2SQLType(
                parseContext.enableLLM() ? Text2SQLType.LLM_OR_RULE : Text2SQLType.ONLY_RULE);
        queryNLReq.setDataSetIds(getDataSetIds(parseContext));
        queryNLReq.setChatAppConfig(parseContext.getAgent().getChatAppConfig());
        queryNLReq.setSelectedParseInfo(parseContext.getRequest().getSelectedParse());
        queryNLReq.setAgentEnabled(parseContext.isAgentEnabled());
        queryNLReq.setDecompositionChild(parseContext.getRequest().isDecompositionChild());
        queryNLReq.setPendingSubQuestions(parseContext.getRequest().getPendingSubQuestions());
        return queryNLReq;
    }

    public static QueryNLReq buildDecomposeQueryNLReq(ParseContext parseContext) {
        QueryNLReq queryNLReq = buildQueryNLReq(parseContext);
        queryNLReq.setPreserveDataSetCandidates(true);
        return queryNLReq;
    }

    /**
     * 校验请求显式指定的 dataSetId 是否在 Agent 允许的数据集白名单内。
     * 当 Agent 限定了非空数据集集合且交集为空时必须拒绝，避免返回空集合被下游误当成“不限制数据集”。
     */
    public static void validateRequestDataSetId(ChatParseReq chatParseReq, Agent agent) {
        if (Objects.isNull(chatParseReq) || Objects.isNull(agent)) {
            return;
        }
        Long requestDataSetId = chatParseReq.getDataSetId();
        if (Objects.isNull(requestDataSetId)) {
            return;
        }
        Set<Long> agentDataSetIds = agent.getDataSetIds();
        if (!CollectionUtils.isEmpty(agentDataSetIds)
                && !agentDataSetIds.contains(requestDataSetId)) {
            throw new InvalidArgumentException(
                    "Requested dataSetId " + requestDataSetId + " is not allowed for this agent");
        }
    }

    private static Set<Long> getDataSetIds(ParseContext parseContext) {
        ChatParseReq chatParseReq = parseContext.getRequest();
        Agent agent = parseContext.getAgent();
        validateRequestDataSetId(chatParseReq, agent);

        Set<Long> dataSetIds = Objects.nonNull(agent)
                ? agent.getDataSetIds() : Collections.emptySet();
        Long requestDataSetId = chatParseReq.getDataSetId();

        if (Objects.nonNull(requestDataSetId)) {
            return new HashSet<>(Collections.singleton(requestDataSetId));
        }
        return dataSetIds != null ? new HashSet<>(dataSetIds) : Collections.emptySet();
    }
}

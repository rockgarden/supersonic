package com.tencent.supersonic.chat.server.util;

import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryReqConverterTest {

    @Test
    void returnsAgentDataSetIdsWhenRequestDoesNotSpecifyDataSetId() {
        ParseContext context = parseContext(null, agentWithDataSets(10L, 20L));

        QueryNLReq req = QueryReqConverter.buildQueryNLReq(context);

        assertEquals(new HashSet<>(Arrays.asList(10L, 20L)), req.getDataSetIds());
        assertNotSame(context.getAgent().getDataSetIds(), req.getDataSetIds());
    }

    @Test
    void preservesEmptyDataSetIdsWhenAgentAllowsAllDatasets() {
        ParseContext context = parseContext(null, agentWithDataSets(-1L));

        QueryNLReq req = QueryReqConverter.buildQueryNLReq(context);

        assertTrue(req.getDataSetIds().isEmpty());
    }

    @Test
    void narrowsToRequestedDataSetIdWhenAllowedByAgent() {
        ParseContext context = parseContext(10L, agentWithDataSets(10L, 20L));

        QueryNLReq req = QueryReqConverter.buildQueryNLReq(context);

        assertEquals(Collections.singleton(10L), req.getDataSetIds());
    }

    @Test
    void usesRequestedDataSetIdWhenAgentAllowsAllDatasets() {
        ParseContext context = parseContext(10L, agentWithDataSets(-1L));

        QueryNLReq req = QueryReqConverter.buildQueryNLReq(context);

        assertEquals(Collections.singleton(10L), req.getDataSetIds());
    }

    @Test
    void rejectsOutOfScopeDataSetIdInsteadOfReturningEmptySet() {
        ParseContext context = parseContext(99L, agentWithDataSets(10L, 20L));

        InvalidArgumentException ex = assertThrows(
                InvalidArgumentException.class,
                () -> QueryReqConverter.buildQueryNLReq(context));

        assertTrue(ex.getMessage().contains("99"));
        assertThrows(
                InvalidArgumentException.class,
                () -> QueryReqConverter.buildDecomposeQueryNLReq(context));
    }

    @Test
    void rejectsExplicitDatasetForAnAgentWithNoConfiguredDatasets() {
        Agent agent = agentWithDataSets();
        ChatParseReq request = ChatParseReq.builder().dataSetId(10L).build();
        assertThrows(InvalidArgumentException.class,
                () -> QueryReqConverter.validateRequestDataSetId(request, agent, true));
    }

    @Test
    void rejectsSelectedParseOutsideAgentScopeBeforePlanning() {
        Agent agent = agentWithDataSets(10L);
        SemanticParseInfo selected = new SemanticParseInfo();
        selected.setDataSet(SchemaElement.builder().id(99L).dataSetId(99L).build());
        ChatParseReq request = ChatParseReq.builder().selectedParse(selected).build();
        assertThrows(InvalidArgumentException.class,
                () -> QueryReqConverter.validateRequestDataSetId(request, agent, true));
    }

    @Test
    void usesRewrittenTextWithoutChangingTheOriginalRequest() {
        ParseContext context = parseContext(null, agentWithDataSets(10L));
        context.setRewrittenQueryText("查询去年收入");
        assertEquals("查询去年收入", QueryReqConverter.buildQueryNLReq(context).getQueryText());
        assertEquals("查询今年收入", context.getRequest().getQueryText());
    }

    @Test
    void agentScopeDoesNotIncludeIdsFromOtherToolTypes() {
        Agent agent = new Agent();
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]},"
                + "{\"type\":\"PLUGIN\",\"dataSetIds\":[99]}]}");
        ParseContext context = parseContext(null, agent);
        context.setAgentEnabled(true);
        assertEquals(Collections.singleton(10L), QueryReqConverter.buildQueryNLReq(context).getDataSetIds());
        context.getRequest().setDataSetId(99L);
        assertThrows(InvalidArgumentException.class, () -> QueryReqConverter.buildQueryNLReq(context));
    }

    private ParseContext parseContext(Long requestDataSetId, Agent agent) {
        ChatParseReq req = ChatParseReq.builder()
                .queryText("查询今年收入")
                .agentId(agent.getId())
                .dataSetId(requestDataSetId)
                .build();
        ParseContext context = new ParseContext(req, new ChatParseResp(1L));
        context.setAgent(agent);
        return context;
    }

    private Agent agentWithDataSets(Long... dataSetIds) {
        Agent agent = new Agent();
        agent.setId(1);
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < dataSetIds.length; i++) {
            if (i > 0) {
                ids.append(",");
            }
            ids.append(dataSetIds[i]);
        }
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[" + ids + "]}]}");
        Set<Long> actual = agent.getDataSetIds();
        if (dataSetIds.length == 1 && dataSetIds[0] == -1L) {
            assertTrue(actual.isEmpty());
        }
        return agent;
    }
}

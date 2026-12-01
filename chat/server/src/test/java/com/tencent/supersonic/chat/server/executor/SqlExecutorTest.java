package com.tencent.supersonic.chat.server.executor;

import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.SemanticQueryResp;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SqlExecutorTest {

    @Test
    void skipsUpdatingChatContextForDecompositionChildRequests() throws Exception {
        SemanticLayerService semanticLayer = mock(SemanticLayerService.class);
        ChatContextService chatContextService = mock(ChatContextService.class);
        SemanticQueryResp queryResp = new SemanticQueryResp();
        queryResp.setColumns(Collections.emptyList());
        queryResp.setResultList(Collections.emptyList());
        when(semanticLayer.queryByReq(any(), any())).thenReturn(queryResp);

        ExecuteContext executeContext = buildExecuteContext(true);
        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            contextUtils.when(() -> ContextUtils.getBean(SemanticLayerService.class))
                    .thenReturn(semanticLayer);
            contextUtils.when(() -> ContextUtils.getBean(ChatContextService.class))
                    .thenReturn(chatContextService);

            QueryResult result = new SqlExecutor().execute(executeContext);

            assertEquals(QueryState.SUCCESS, result.getQueryState());
            verify(chatContextService, never()).getOrCreateContext(any());
            verify(chatContextService, never()).updateContext(any());
        }
    }

    @Test
    void updatesChatContextForNormalRequests() throws Exception {
        SemanticLayerService semanticLayer = mock(SemanticLayerService.class);
        ChatContextService chatContextService = mock(ChatContextService.class);
        SemanticQueryResp queryResp = new SemanticQueryResp();
        queryResp.setColumns(Collections.emptyList());
        queryResp.setResultList(Collections.emptyList());
        when(semanticLayer.queryByReq(any(), any())).thenReturn(queryResp);
        ChatContext chatCtx = new ChatContext();
        chatCtx.setChatId(5);
        when(chatContextService.getOrCreateContext(5)).thenReturn(chatCtx);

        ExecuteContext executeContext = buildExecuteContext(false);
        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            contextUtils.when(() -> ContextUtils.getBean(SemanticLayerService.class))
                    .thenReturn(semanticLayer);
            contextUtils.when(() -> ContextUtils.getBean(ChatContextService.class))
                    .thenReturn(chatContextService);

            QueryResult result = new SqlExecutor().execute(executeContext);

            assertEquals(QueryState.SUCCESS, result.getQueryState());
            verify(chatContextService).getOrCreateContext(5);
            verify(chatContextService).updateContext(chatCtx);
        }
    }

    private ExecuteContext buildExecuteContext(boolean decompositionChild) {
        ChatExecuteReq req = new ChatExecuteReq();
        req.setChatId(5);
        req.setQueryId(10L);
        req.setParseId(1);
        req.setUser(User.get(1L, "admin"));
        req.setDecompositionChild(decompositionChild);

        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode("METRIC_ENTITY");
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setCorrectedS2SQL("SELECT 1");
        sqlInfo.setQuerySQL("SELECT 1");
        parseInfo.setSqlInfo(sqlInfo);

        ExecuteContext context = new ExecuteContext(req);
        context.setParseInfo(parseInfo);
        return context;
    }
}

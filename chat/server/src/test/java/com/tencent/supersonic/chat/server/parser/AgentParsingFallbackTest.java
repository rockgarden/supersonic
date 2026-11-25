package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.common.config.EmbeddingConfig;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.common.service.impl.ExemplarServiceImpl;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class AgentParsingFallbackTest {

    @Test
    void triesLlmWhenMappingHasNoParseCandidate() {
        ParseContext context = context(false);
        ChatLayerService service = mock(ChatLayerService.class);
        List<Text2SQLType> modes = new ArrayList<>();
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq request = invocation.getArgument(0);
            modes.add(request.getText2SQLType());
            assertEquals(Collections.singleton(2L), request.getDataSetIds());
            ParseResp response = new ParseResp(request.getQueryText());
            if (request.getText2SQLType() == Text2SQLType.NONE) {
                response.setState(ParseResp.ParseState.FAILED);
                response.setErrorMsg("No semantic queries can be parsed out.");
            } else {
                assertNull(request.getSelectedParseInfo());
                response.setState(ParseResp.ParseState.COMPLETED);
                response.setSelectedParses(Collections.singletonList(new SemanticParseInfo()));
            }
            return response;
        });
        ParserConfig config = mock(ParserConfig.class);
        when(config.getParameterValue(any())).thenReturn("3");
        EmbeddingConfig embedding = mock(EmbeddingConfig.class);
        when(embedding.getMemoryCollectionName(1)).thenReturn("memory");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(anyString(), anyString(), anyInt()))
                .thenReturn(Collections.emptyList());

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(config);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embedding);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            new NL2SQLParser().parseAgent(context);
        }

        assertEquals(List.of(Text2SQLType.NONE, Text2SQLType.LLM_OR_RULE), modes);
        assertEquals(ParseResp.ParseState.COMPLETED, context.getResponse().getState());
        assertEquals(1, context.getResponse().getSelectedParses().size());
    }

    @Test
    void doesNotTryLlmWhenDisabledAndPreservesFailure() {
        ParseContext context = context(true);
        ChatLayerService service = mock(ChatLayerService.class);
        List<Text2SQLType> modes = new ArrayList<>();
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq request = invocation.getArgument(0);
            modes.add(request.getText2SQLType());
            ParseResp response = new ParseResp(request.getQueryText());
            response.setState(ParseResp.ParseState.FAILED);
            response.setErrorMsg("No semantic queries can be parsed out.");
            return response;
        });
        ParserConfig config = mock(ParserConfig.class);
        when(config.getParameterValue(any())).thenReturn("3");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(config);
            new NL2SQLParser().parseAgent(context);
        }

        assertEquals(Collections.singletonList(Text2SQLType.ONLY_RULE), modes);
        assertEquals(ParseResp.ParseState.FAILED, context.getResponse().getState());
        assertEquals("No semantic queries can be parsed out.", context.getResponse().getErrorMsg());
    }

    private ParseContext context(boolean disableLlm) {
        ChatParseReq request = ChatParseReq.builder().queryId(1L)
                .queryText("各公司员工都有多少人").disableLLM(disableLlm).build();
        ParseContext context = new ParseContext(request, new ChatParseResp(1L));
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[2]}]}");
        agent.setChatAppConfig(Collections.emptyMap());
        context.setAgent(agent);
        context.setAgentEnabled(true);
        return context;
    }
}

package com.tencent.supersonic.chat.server.processor;

import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.parser.PlainTextParser;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.processor.execute.DataInterpretProcessor;
import com.tencent.supersonic.chat.server.processor.parse.QueryRecommendProcessor;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlainTextProcessorGuardTest {

    @Test
    void dataInterpretProcessorSkipsPlainTextResult() {
        Agent agent = new Agent();
        agent.setChatAppConfig(Collections.singletonMap(
                DataInterpretProcessor.APP_KEY, ChatApp.builder().enable(true).build()));

        ExecuteContext plainTextCtx = new ExecuteContext(new ChatExecuteReq());
        plainTextCtx.setAgent(agent);
        SemanticParseInfo plainParse = new SemanticParseInfo();
        plainParse.setQueryMode(PlainTextParser.QUERY_MODE);
        plainTextCtx.setParseInfo(plainParse);
        QueryResult result = new QueryResult();
        result.setTextResult("本助手支持销售主题查询");
        plainTextCtx.setResponse(result);

        DataInterpretProcessor processor = new DataInterpretProcessor();
        assertFalse(processor.accept(plainTextCtx));

        SemanticParseInfo sqlParse = new SemanticParseInfo();
        sqlParse.setQueryMode("LLM_S2SQL");
        plainTextCtx.setParseInfo(sqlParse);
        assertTrue(processor.accept(plainTextCtx));
    }

    @Test
    void queryRecommendProcessorSkipsPlainTextParse() {
        QueryRecommendProcessor processor = new QueryRecommendProcessor();

        ParseContext plainTextCtx = new ParseContext(
                ChatParseReq.builder().queryText("你能做什么").build(), new ChatParseResp(1L));
        SemanticParseInfo plainParse = new SemanticParseInfo();
        plainParse.setQueryMode(PlainTextParser.QUERY_MODE);
        plainTextCtx.getResponse().getSelectedParses().add(plainParse);
        assertFalse(processor.accept(plainTextCtx));

        ParseContext routedCtx = new ParseContext(
                ChatParseReq.builder().queryText("你能做什么").build(), new ChatParseResp(2L));
        routedCtx.setRouteToPlainText(true);
        assertFalse(processor.accept(routedCtx));

        ParseContext sqlCtx = new ParseContext(
                ChatParseReq.builder().queryText("查销售额").build(), new ChatParseResp(3L));
        SemanticParseInfo sqlParse = new SemanticParseInfo();
        sqlParse.setQueryMode("LLM_S2SQL");
        sqlCtx.getResponse().getSelectedParses().add(sqlParse);
        assertTrue(processor.accept(sqlCtx));
    }
}

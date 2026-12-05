package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlainTextParserTest {

    private final PlainTextParser parser = new PlainTextParser();

    @Test
    void acceptsAgentWithoutTools() {
        Agent agent = new Agent();
        agent.setToolConfig("{\"tools\":[]}");
        ParseContext context = buildContext(agent);

        assertTrue(parser.accept(context));
        parser.parse(context);
        assertEquals(1, context.getResponse().getSelectedParses().size());
        assertEquals(PlainTextParser.QUERY_MODE,
                context.getResponse().getSelectedParses().get(0).getQueryMode());
        assertEquals(ParseResp.ParseState.COMPLETED, context.getResponse().getState());
    }

    @Test
    void skipsAgentWithToolsUnlessRoutedFromIntent() {
        Agent agent = new Agent();
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1]}]}");
        ParseContext context = buildContext(agent);

        assertFalse(parser.accept(context));

        context.setRouteToPlainText(true);
        context.setPlainTextRouteReason("询问助理能力与数据范围");
        assertTrue(parser.accept(context));

        parser.parse(context);
        assertEquals(1, context.getResponse().getSelectedParses().size());
        SemanticParseInfo parseInfo = context.getResponse().getSelectedParses().get(0);
        assertEquals(PlainTextParser.QUERY_MODE, parseInfo.getQueryMode());
        assertEquals("INTENT_NON_DATA_QUERY",
                parseInfo.getProperties().get(PlainTextParser.PROP_ROUTE_SOURCE));
        assertEquals("询问助理能力与数据范围",
                parseInfo.getProperties().get(PlainTextParser.PROP_ROUTE_REASON));
    }

    @Test
    void skipsWhenAnotherParserAlreadySelectedParse() {
        Agent agent = new Agent();
        agent.setToolConfig("{\"tools\":[{\"type\":\"PLUGIN\",\"plugins\":[1]}]}");
        ParseContext context = buildContext(agent);
        context.setRouteToPlainText(true);
        SemanticParseInfo pluginParse = new SemanticParseInfo();
        pluginParse.setQueryMode("WEB_PAGE");
        context.getResponse().getSelectedParses().add(pluginParse);

        assertFalse(parser.accept(context));
    }

    private ParseContext buildContext(Agent agent) {
        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("你能查哪些数据？").queryId(1L).build(),
                new ChatParseResp(1L));
        context.setAgent(agent);
        return context;
    }
}

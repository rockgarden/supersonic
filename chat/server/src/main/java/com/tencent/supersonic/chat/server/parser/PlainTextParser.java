package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import org.apache.commons.lang3.StringUtils;

import java.util.HashMap;
import java.util.Map;

public class PlainTextParser implements ChatQueryParser {

    public static final String QUERY_MODE = "PLAIN_TEXT";
    public static final String PROP_ROUTE_SOURCE = "plainTextRouteSource";
    public static final String PROP_ROUTE_REASON = "plainTextRouteReason";

    @Override
    public boolean accept(ParseContext parseContext) {
        if (parseContext == null || parseContext.getAgent() == null
                || parseContext.getResponse() == null) {
            return false;
        }
        if (!parseContext.getResponse().getSelectedParses().isEmpty()) {
            return false;
        }
        return !parseContext.getAgent().containsAnyTool() || parseContext.isRouteToPlainText();
    }

    @Override
    public void parse(ParseContext parseContext) {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode(QUERY_MODE);
        parseInfo.setId(1);
        if (parseContext.isRouteToPlainText()) {
            Map<String, Object> properties = new HashMap<>();
            properties.put(PROP_ROUTE_SOURCE, "INTENT_NON_DATA_QUERY");
            if (StringUtils.isNotBlank(parseContext.getPlainTextRouteReason())) {
                properties.put(PROP_ROUTE_REASON, parseContext.getPlainTextRouteReason());
            }
            parseInfo.setProperties(properties);
        }
        parseContext.getResponse().getSelectedParses().add(parseInfo);
        parseContext.getResponse().setState(ParseResp.ParseState.COMPLETED);
    }
}

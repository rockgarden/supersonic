package com.tencent.supersonic.headless.chat.s2sql;

import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.llm.LLMRequestService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_FIELDS_COUNT_THRESHOLD;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_LINKING_VALUE_ENABLE;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_STRATEGY_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LLMRequestServiceTest {

    @Test
    void rewrittenQuestionDoesNotChangeOriginalRequest() {
        ParserConfig config = mock(ParserConfig.class);
        when(config.getParameterValue(PARSER_FIELDS_COUNT_THRESHOLD)).thenReturn("6");
        when(config.getParameterValue(PARSER_LINKING_VALUE_ENABLE)).thenReturn("false");
        when(config.getParameterValue(PARSER_STRATEGY_TYPE)).thenReturn("ONE_PASS_SELF_CONSISTENCY");
        LLMRequestService service = new LLMRequestService();
        ReflectionTestUtils.setField(service, "parserConfig", config);

        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("sales").build());
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("original question");
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));

        assertEquals("rewritten question", service.getLlmReq(context, 1L, "rewritten question")
                .getQueryText());
        assertEquals("original question", request.getQueryText());
        assertEquals("original question", service.getLlmReq(context, 1L).getQueryText());
    }
}

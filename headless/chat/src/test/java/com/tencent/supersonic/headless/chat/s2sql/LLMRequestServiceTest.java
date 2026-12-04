package com.tencent.supersonic.headless.chat.s2sql;

import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.llm.LLMRequestService;
import com.tencent.supersonic.headless.chat.parser.llm.PromptHelper;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_FIELDS_COUNT_THRESHOLD;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_LINKING_VALUE_ENABLE;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_STRATEGY_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    @Test
    void populatesDataSetDescriptionAndRendersTableDescriptionWhenPresent() {
        ParserConfig config = mock(ParserConfig.class);
        when(config.getParameterValue(PARSER_FIELDS_COUNT_THRESHOLD)).thenReturn("6");
        when(config.getParameterValue(PARSER_LINKING_VALUE_ENABLE)).thenReturn("false");
        when(config.getParameterValue(PARSER_STRATEGY_TYPE)).thenReturn("ONE_PASS_SELF_CONSISTENCY");
        LLMRequestService service = new LLMRequestService();
        ReflectionTestUtils.setField(service, "parserConfig", config);
        PromptHelper promptHelper = new PromptHelper();

        DataSetSchema schemaWithDesc = new DataSetSchema();
        schemaWithDesc.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L)
                .name("超音数数据集").description("包含超音数访问统计相关的指标和维度等").build());
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("访问过超音数的部门有哪些？");
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schemaWithDesc)));

        LLMReq llmReq = service.getLlmReq(context, 1L);
        assertEquals("包含超音数访问统计相关的指标和维度等", llmReq.getSchema().getDataSetDescription());
        String schemaStr = promptHelper.buildSchemaStr(llmReq);
        assertTrue(schemaStr.contains(
                "Table=[超音数数据集], TableDescription=[包含超音数访问统计相关的指标和维度等],"));

        DataSetSchema schemaWithoutDesc = new DataSetSchema();
        schemaWithoutDesc.setDataSet(
                SchemaElement.builder().id(2L).dataSetId(2L).name("歌手数据集").build());
        ChatQueryContext noDescCtx = new ChatQueryContext(request);
        noDescCtx.setSemanticSchema(new SemanticSchema(Collections.singletonList(schemaWithoutDesc)));
        String noDescSchemaStr = promptHelper.buildSchemaStr(service.getLlmReq(noDescCtx, 2L));
        assertTrue(noDescSchemaStr.contains("Table=[歌手数据集], PartitionTimeField="));
        assertFalse(noDescSchemaStr.contains("TableDescription="));
    }
}

package com.tencent.supersonic.headless.chat.s2sql;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaValueMap;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.llm.LLMParserConfig;
import com.tencent.supersonic.headless.chat.parser.llm.LLMRequestService;
import com.tencent.supersonic.headless.chat.parser.llm.LLMResponseService;
import com.tencent.supersonic.headless.chat.parser.llm.LLMSqlParser;
import com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy;
import com.tencent.supersonic.headless.chat.parser.llm.ParseResult;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlResp;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LLMSqlParserTest {

    private static final String HALLUCINATED_SQL =
            "WITH daily_visits AS (SELECT data_date, SUM(visit_count) AS total_visits "
                    + "FROM 超音数数据集 WHERE data_date >= '2026-01-01' GROUP BY data_date) "
                    + "SELECT data_date FROM daily_visits ORDER BY total_visits DESC LIMIT 1";

    private static final String VALID_SQL =
            "WITH DailyVisits AS (SELECT `数据日期`, SUM(`访问次数`) AS `访问次数` "
                    + "FROM `超音数数据集` WHERE `数据日期` >= '2026-01-01' GROUP BY `数据日期`) "
                    + "SELECT `数据日期` FROM DailyVisits ORDER BY `访问次数` DESC LIMIT 1";

    @Test
    void setFilter() {
        SemanticSchema mockSemanticSchema = Mockito.mock(SemanticSchema.class);

        List<SchemaElement> dimensions = new ArrayList<>();
        List<SchemaValueMap> schemaValueMaps = new ArrayList<>();
        SchemaValueMap value1 = new SchemaValueMap();
        value1.setBizName("杰伦");
        value1.setTechName("周杰伦");
        value1.setAlias(Arrays.asList("周杰倫", "Jay Chou", "周董", "周先生"));
        schemaValueMaps.add(value1);

        SchemaElement schemaElement = SchemaElement.builder().bizName("singer_name").name("歌手名")
                .dataSetId(2L).schemaValueMaps(schemaValueMaps).build();
        dimensions.add(schemaElement);

        SchemaElement schemaElement2 =
                SchemaElement.builder().bizName("publish_time").name("发布时间").dataSetId(2L).build();
        dimensions.add(schemaElement2);

        when(mockSemanticSchema.getDimensions()).thenReturn(dimensions);

        List<SchemaElement> metrics = new ArrayList<>();
        SchemaElement metric =
                SchemaElement.builder().bizName("play_count").name("播放量").dataSetId(2L).build();
        metrics.add(metric);

        when(mockSemanticSchema.getMetrics()).thenReturn(metrics);
    }

    @Test
    void retriesLocallyWithFeedbackAndKeepsTemperatureZeroWhenColumnsAreHallucinated() {
        LLMRequestService requestService = mock(LLMRequestService.class);
        LLMResponseService responseService = mock(LLMResponseService.class);
        LLMParserConfig llmParserConfig = new LLMParserConfig();
        llmParserConfig.setRecallMaxRetries(3);
        ParserConfig parserConfig = mockParserConfig(true, false);

        ChatQueryContext queryCtx = buildQueryContext();
        LLMReq llmReq = buildLlmReq();
        when(requestService.getDataSetId(queryCtx)).thenReturn(1L);
        when(requestService.getLlmReq(queryCtx, 1L)).thenReturn(llmReq);

        List<String> capturedFeedbacks = new ArrayList<>();
        List<Double> capturedTemperatures = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger(0);
        when(requestService.runText2SQL(any(LLMReq.class))).thenAnswer(invocation -> {
            LLMReq req = invocation.getArgument(0);
            capturedFeedbacks.add(req.getRetryFeedback());
            capturedTemperatures.add(req.getChatAppConfig()
                    .get(OnePassSCSqlGenStrategy.APP_KEY).getChatModelConfig().getTemperature());
            LLMResp resp = new LLMResp();
            resp.setSqlOutput(callCount.incrementAndGet() == 1 ? HALLUCINATED_SQL : VALID_SQL);
            return resp;
        });
        when(responseService.getDeduplicationSqlResp(anyInt(), any(LLMResp.class)))
                .thenAnswer(invocation -> {
                    LLMResp resp = invocation.getArgument(1);
                    return Collections.singletonMap(resp.getSqlOutput(),
                            new LLMSqlResp(1.0, Collections.emptyList()));
                });

        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            stubBeans(contextUtils, requestService, responseService, llmParserConfig, parserConfig);
            new LLMSqlParser().parse(queryCtx);
        }

        verify(requestService, times(2)).runText2SQL(llmReq);
        assertNull(capturedFeedbacks.get(0));
        assertNotNull(capturedFeedbacks.get(1));
        assertTrue(capturedFeedbacks.get(1).contains("data_date"));
        assertTrue(capturedFeedbacks.get(1).contains("visit_count"));
        assertEquals(0.0, capturedTemperatures.get(0));
        assertEquals(0.0, capturedTemperatures.get(1));
        assertEquals("今年以来访问次数最高的一天是哪一天", llmReq.getQueryText());
        assertNull(llmReq.getRetryFeedback());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(responseService, times(1)).addParseInfo(eq(queryCtx), any(ParseResult.class),
                sqlCaptor.capture(), anyDouble());
        assertEquals(VALID_SQL, sqlCaptor.getValue());
    }

    @Test
    void filtersInvalidCandidatesWithoutRetryingWhenAtLeastOneCandidateIsValid() {
        LLMRequestService requestService = mock(LLMRequestService.class);
        LLMResponseService responseService = mock(LLMResponseService.class);
        LLMParserConfig llmParserConfig = new LLMParserConfig();
        llmParserConfig.setRecallMaxRetries(3);
        ParserConfig parserConfig = mockParserConfig(true, false);

        ChatQueryContext queryCtx = buildQueryContext();
        LLMReq llmReq = buildLlmReq();
        when(requestService.getDataSetId(queryCtx)).thenReturn(1L);
        when(requestService.getLlmReq(queryCtx, 1L)).thenReturn(llmReq);
        when(requestService.runText2SQL(any(LLMReq.class))).thenReturn(new LLMResp());

        Map<String, LLMSqlResp> mixedCandidates = new LinkedHashMap<>();
        mixedCandidates.put(HALLUCINATED_SQL, new LLMSqlResp(0.5, Collections.emptyList()));
        mixedCandidates.put(VALID_SQL, new LLMSqlResp(0.5, Collections.emptyList()));
        when(responseService.getDeduplicationSqlResp(anyInt(), any(LLMResp.class)))
                .thenReturn(mixedCandidates);

        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            stubBeans(contextUtils, requestService, responseService, llmParserConfig, parserConfig);
            new LLMSqlParser().parse(queryCtx);
        }

        verify(requestService, times(1)).runText2SQL(llmReq);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(responseService, times(1)).addParseInfo(eq(queryCtx), any(ParseResult.class),
                sqlCaptor.capture(), anyDouble());
        assertEquals(VALID_SQL, sqlCaptor.getValue());
    }

    @Test
    void fallsBackToLastCandidateWhenRetriesAreExhausted() {
        LLMRequestService requestService = mock(LLMRequestService.class);
        LLMResponseService responseService = mock(LLMResponseService.class);
        LLMParserConfig llmParserConfig = new LLMParserConfig();
        llmParserConfig.setRecallMaxRetries(2);
        ParserConfig parserConfig = mockParserConfig(true, false);

        ChatQueryContext queryCtx = buildQueryContext();
        LLMReq llmReq = buildLlmReq();
        when(requestService.getDataSetId(queryCtx)).thenReturn(1L);
        when(requestService.getLlmReq(queryCtx, 1L)).thenReturn(llmReq);

        LLMResp resp = new LLMResp();
        resp.setSqlOutput(HALLUCINATED_SQL);
        when(requestService.runText2SQL(any(LLMReq.class))).thenReturn(resp);
        when(responseService.getDeduplicationSqlResp(anyInt(), any(LLMResp.class)))
                .thenReturn(Collections.singletonMap(HALLUCINATED_SQL,
                        new LLMSqlResp(1.0, Collections.emptyList())));

        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            stubBeans(contextUtils, requestService, responseService, llmParserConfig, parserConfig);
            new LLMSqlParser().parse(queryCtx);
        }

        verify(requestService, times(2)).runText2SQL(llmReq);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(responseService, times(1)).addParseInfo(eq(queryCtx), any(ParseResult.class),
                sqlCaptor.capture(), anyDouble());
        assertEquals(HALLUCINATED_SQL, sqlCaptor.getValue());
    }

    @Test
    void skipsValidationRetryWhenFeatureFlagIsDisabled() {
        LLMRequestService requestService = mock(LLMRequestService.class);
        LLMResponseService responseService = mock(LLMResponseService.class);
        LLMParserConfig llmParserConfig = new LLMParserConfig();
        llmParserConfig.setRecallMaxRetries(3);
        ParserConfig parserConfig = mockParserConfig(false, false);

        ChatQueryContext queryCtx = buildQueryContext();
        LLMReq llmReq = buildLlmReq();
        when(requestService.getDataSetId(queryCtx)).thenReturn(1L);
        when(requestService.getLlmReq(queryCtx, 1L)).thenReturn(llmReq);

        LLMResp resp = new LLMResp();
        resp.setSqlOutput(HALLUCINATED_SQL);
        when(requestService.runText2SQL(any(LLMReq.class))).thenReturn(resp);
        when(responseService.getDeduplicationSqlResp(anyInt(), any(LLMResp.class)))
                .thenReturn(Collections.singletonMap(HALLUCINATED_SQL,
                        new LLMSqlResp(1.0, Collections.emptyList())));

        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            stubBeans(contextUtils, requestService, responseService, llmParserConfig, parserConfig);
            new LLMSqlParser().parse(queryCtx);
        }

        verify(requestService, times(1)).runText2SQL(llmReq);
        verify(responseService, times(1)).addParseInfo(eq(queryCtx), any(ParseResult.class),
                eq(HALLUCINATED_SQL), anyDouble());
    }

    private void stubBeans(MockedStatic<ContextUtils> contextUtils,
            LLMRequestService requestService, LLMResponseService responseService,
            LLMParserConfig llmParserConfig, ParserConfig parserConfig) {
        contextUtils.when(() -> ContextUtils.getBean(LLMRequestService.class))
                .thenReturn(requestService);
        contextUtils.when(() -> ContextUtils.getBean(LLMResponseService.class))
                .thenReturn(responseService);
        contextUtils.when(() -> ContextUtils.getBean(LLMParserConfig.class))
                .thenReturn(llmParserConfig);
        contextUtils.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
    }

    private ParserConfig mockParserConfig(boolean schemaValidateRetryEnable,
            boolean ruleCorrectorEnable) {
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SCHEMA_VALIDATE_RETRY_ENABLE))
                .thenReturn(String.valueOf(schemaValidateRetryEnable));
        when(parserConfig.getParameterValue(ParserConfig.PARSER_RULE_CORRECTOR_ENABLE))
                .thenReturn(String.valueOf(ruleCorrectorEnable));
        return parserConfig;
    }

    private ChatQueryContext buildQueryContext() {
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("今年以来访问次数最高的一天是哪一天");
        request.setText2SQLType(Text2SQLType.LLM_OR_RULE);
        ChatQueryContext queryCtx = new ChatQueryContext(request);

        DataSetSchema dataSetSchema = new DataSetSchema();
        dataSetSchema.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("超音数数据集")
                .bizName("s2").build());
        dataSetSchema.setMetrics(new HashSet<>(Collections.singletonList(
                SchemaElement.builder().id(3L).dataSetId(1L).name("访问次数").bizName("pv").build())));
        dataSetSchema.setDimensions(new HashSet<>(Collections.singletonList(
                SchemaElement.builder().id(3L).dataSetId(1L).name("数据日期").bizName("imp_date")
                        .build())));
        queryCtx.setSemanticSchema(new SemanticSchema(Collections.singletonList(dataSetSchema)));
        return queryCtx;
    }

    private LLMReq buildLlmReq() {
        LLMReq llmReq = new LLMReq();
        llmReq.setQueryText("今年以来访问次数最高的一天是哪一天");
        LLMReq.LLMSchema schema = new LLMReq.LLMSchema();
        schema.setDataSetId(1L);
        schema.setDataSetName("超音数数据集");
        schema.setMetrics(Collections.singletonList(
                SchemaElement.builder().id(3L).dataSetId(1L).name("访问次数").bizName("pv").build()));
        schema.setDimensions(Collections.singletonList(
                SchemaElement.builder().id(3L).dataSetId(1L).name("数据日期").bizName("imp_date")
                        .build()));
        llmReq.setSchema(schema);
        ChatModelConfig modelConfig = ChatModelConfig.builder().temperature(0.0).build();
        llmReq.setChatAppConfig(Collections.singletonMap(OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().chatModelConfig(modelConfig).build()));
        return llmReq;
    }
}

package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.rule.metric.MetricTopNQuery;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class AgentDataSetMapperTest {

    @Test
    void acceptsSingleObjectResponseWithoutSelectingFallbackDataset() {
        DataSetSchema first = new DataSetSchema();
        first.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("访问数据")
                .type(SchemaElementType.DATASET).build());
        DataSetSchema second = new DataSetSchema();
        second.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据")
                .type(SchemaElementType.DATASET).build());
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("利润最高的品牌和访问次数");
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn(
                "{\"dataSetId\":2,\"dataSetName\":\"企业数据\",\"score\":85,\"reason\":\"利润\"}",
                "{\"dataSetId\":999,\"dataSetName\":\"未知\",\"score\":99}");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertEquals(Collections.singleton(2L), context.getAgentSelectedDataSetIds());
            assertEquals(2L, context.getDataSetCandidates().get(0).getDataSetId());
            assertFalse(context.getDataSetCandidates().get(0).isFallback());

            // 单对象响应无效（dataSetId 不在可用列表）时：多数据集默认不再伪造 top-1 兜底，
            // 标记 recallFailed=true 且 agentSelectedDataSetIds 留空交由启发式 Mapper 接手
            QueryNLReq legacy = new QueryNLReq();
            legacy.setQueryText("利润最高的品牌和访问次数");
            legacy.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                    ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
            ChatQueryContext invalid = new ChatQueryContext(legacy);
            invalid.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
            new AgentDataSetMapper().doMap(invalid);
            assertNull(invalid.getAgentSelectedDataSetIds());
            assertTrue(invalid.isDataSetRecallFailed());
            assertFalse(invalid.isNoMatchingDataSet());
        }
    }

    @Test
    void explicitVisitCountIsNotRemovedByAnUnmentionedLongerMetric() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        schema.setMetrics(new HashSet<>(Arrays.asList(
                element(2, "访问用户数", "uv", SchemaElementType.METRIC),
                element(3, "访问次数", "pv", SchemaElementType.METRIC),
                element(4, "人均访问次数", "pv_avg", SchemaElementType.METRIC))));
        schema.setDimensions(new HashSet<>(Arrays.asList(
                element(5, "部门", "department", SchemaElementType.DIMENSION),
                element(6, "页面", "page", SchemaElementType.DIMENSION))));
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("分别查询过去30天访问次数最高的部门top3、周杰伦播放量");
        request.setDataSetIds(Collections.singleton(1L));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));

        new AgentDataSetMapper().matchExplicitMetricsAndDimensions(
                request.getQueryText(), schema, 1L, context.getMapInfo());
        MapFilter.filter(context);
        List<SchemaElementMatch> matches = context.getMapInfo().getMatchedElements(1L);

        assertEquals(Collections.singletonList("访问次数"), matches.stream()
                .filter(match -> match.getElement().getType() == SchemaElementType.METRIC)
                .map(match -> match.getElement().getName()).collect(Collectors.toList()));
        assertEquals(Collections.singletonList("部门"), matches.stream()
                .filter(match -> match.getElement().getType() == SchemaElementType.DIMENSION)
                .map(match -> match.getElement().getName()).collect(Collectors.toList()));

        MetricTopNQuery topN = new MetricTopNQuery();
        topN.getParseInfo().getElementMatches().addAll(topN.match(matches, context));
        topN.fillParseInfo(context, 1L);
        assertEquals("pv", topN.getParseInfo().getOrders().iterator().next().getColumn());
    }

    @Test
    void matchesAliasesWithoutAddingUnrelatedFields() {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement users = element(2, "访问用户数", "uv", SchemaElementType.METRIC);
        users.setAlias(Collections.singletonList("访问人数"));
        schema.setMetrics(new HashSet<>(Arrays.asList(users,
                element(3, "访问次数", "pv", SchemaElementType.METRIC))));

        QueryNLReq request = new QueryNLReq();
        request.setQueryText("访问人数");
        ChatQueryContext context = new ChatQueryContext(request);
        new AgentDataSetMapper().matchExplicitMetricsAndDimensions(
                request.getQueryText(), schema, 1L, context.getMapInfo());

        List<SchemaElementMatch> matches = context.getMapInfo().getMatchedElements(1L);
        assertEquals(1, matches.size());
        assertEquals("访问用户数", matches.get(0).getElement().getName());
        assertEquals("访问人数", matches.get(0).getDetectWord());
    }

    @Test
    void doesNotMatchAnIdentifierInsideAnUnrelatedEnglishWord() {
        DataSetSchema schema = new DataSetSchema();
        schema.setMetrics(Collections.singleton(
                element(2, "年龄", "age", SchemaElementType.METRIC)));
        QueryNLReq request = new QueryNLReq();
        ChatQueryContext context = new ChatQueryContext(request);
        AgentDataSetMapper mapper = new AgentDataSetMapper();

        mapper.matchExplicitMetricsAndDimensions("average sales", schema, 1L,
                context.getMapInfo());
        assertEquals(0, context.getMapInfo().getMatchedElements(1L).size());
        mapper.matchExplicitMetricsAndDimensions("AGE统计", schema, 1L, context.getMapInfo());
        assertEquals(1, context.getMapInfo().getMatchedElements(1L).size());
    }

    /**
     * 验证 AgentDataSetMapper#doMap(ChatQueryContext) 的 prompt 渲染与单候选采纳：
     * 输入 1 个数据集（id=1「访问数据」，含指标「访问次数」）和查询「访问次数是多少？」，
     * mock LLM 返回单候选 JSON（dataSetId=1, score=90）。
     * 断言：prompt 包含「可用数据集」「用户查询」区块及模板 JSON 示例；
     * 单候选无需精排，getAgentSelectedDataSetIds() 为 {1L}。
     */
    @Test
    void datasetMappingRendersPromptAndAcceptsSingleCandidate() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        schema.setMetrics(Collections.singleton(element(2, "访问次数", "pv", SchemaElementType.METRIC)));
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("访问次数是多少？");
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString()))
                .thenReturn("[{\"dataSetId\":1,\"dataSetName\":\"访问数据\",\"score\":90,\"reason\":\"指标匹配\"}]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            new AgentDataSetMapper().doMap(context);

            ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
            org.mockito.Mockito.verify(model).generate(prompt.capture());
            assertTrue(prompt.getValue().contains("# 可用数据集\n\nDataSet #1"));
            assertTrue(prompt.getValue().contains("# 用户查询\n访问次数是多少？"));
            assertTrue(prompt.getValue().contains(
                    "[{\"dataSetId\":21,\"dataSetName\":\"数据集A\",\"score\":90," + "\"reason\":\"核心指标直接匹配\"}]"));
            assertFalse(prompt.getValue().contains("供后续拆解判断使用"));
            assertEquals(Collections.singleton(1L), context.getAgentSelectedDataSetIds());
        }
    }

    @Test
    void decompositionMappingUsesCoveragePromptAndPreservesCandidates() {
        DataSetSchema visits = new DataSetSchema();
        visits.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("访问数据")
                .type(SchemaElementType.DATASET).build());
        DataSetSchema sales = new DataSetSchema();
        sales.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("销售数据")
                .type(SchemaElementType.DATASET).build());
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("访问次数是多少？销售额是多少？");
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Arrays.asList(visits, sales)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn(
                "[{\"dataSetId\":1,\"dataSetName\":\"访问数据\",\"score\":90,\"reason\":\"访问次数\"},"
                + "{\"dataSetId\":2,\"dataSetName\":\"销售数据\",\"score\":80,\"reason\":\"销售额\"}]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            new AgentDataSetMapper().doMap(context);

            ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
            org.mockito.Mockito.verify(model).generate(prompt.capture());
            assertTrue(prompt.getValue().contains("供后续拆解判断使用"));
            assertTrue(prompt.getValue().contains("优先覆盖不同需求"));
            assertTrue(prompt.getValue().contains("# 用户查询\n访问次数是多少？销售额是多少？"));
            assertTrue(prompt.getValue().contains("DataSet #1"));
            assertTrue(prompt.getValue().contains("DataSet #2"));
            assertEquals(Arrays.asList(1L, 2L), context.getDataSetCandidates().stream()
                    .map(candidate -> candidate.getDataSetId()).collect(Collectors.toList()));
            assertEquals(new HashSet<>(Arrays.asList(1L, 2L)), context.getAgentSelectedDataSetIds());
        }
    }

    @Test
    void decompositionMappingUsesTheConfiguredModelAndBoundsItsTimeout() {
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(90L).build();
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("query");
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn("response");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenAnswer(invocation -> {
                        ChatModelConfig selected = invocation.getArgument(0);
                        assertEquals("model", selected.getModelName());
                        assertEquals(30L, selected.getTimeOut());
                        return model;
                    });
            assertEquals("response", new AgentDataSetMapper().callLLM("{{question}}",
                    Collections.singletonMap("question", "query"), new ChatQueryContext(request)));
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("AgentDataSetMapper"), eq("query"), eq("query"), eq("response"),
                    anyLong()));
            provider.verify(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)));
            provider.verifyNoMoreInteractions();
        }
        assertEquals(90L, config.getTimeOut());
    }

    @Test
    void marksFallbackCandidateWhenDatasetMatchingFails() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        // 遗留流（非 preserve）：LLM 输出无法解析时仍兜底首个可用数据集，避免单数据集解析流程中断
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("query");
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn("invalid output");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertEquals(Collections.singleton(1L), context.getAgentSelectedDataSetIds());
        }
    }

    @Test
    void preserveModeDoesNotFabricateFallbackWhenNoCandidates() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("员工工资是多少");
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn("invalid output");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            // preserve 流（拆解/意图分析召回）不伪造 top-1 兜底：诚实返回空候选，供覆盖判定区分
            // "无真实匹配"与"召回失败"，绝不让无关数据集混入后续解析
            assertTrue(context.getDataSetCandidates().isEmpty());
            assertNull(context.getAgentSelectedDataSetIds());
            // LLM 输出非法（非 []）属于"召回失败"，应被标记以区别于真实无匹配。
            assertTrue(context.isDataSetRecallFailed());
        }
    }

    @Test
    void preserveModeGenuineEmptyArrayIsNotFabricatedAndIsNotRecallFailure() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("杭州的出租车有多少");
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        // LLM 明确返回 []：这是"真实无匹配"，不是召回失败，不应伪造兜底。
        when(model.generate(anyString())).thenReturn("[]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertTrue(context.getDataSetCandidates().isEmpty());
            assertNull(context.getAgentSelectedDataSetIds());
            // 真实无匹配：不标记召回失败，标记 noMatchingDataSet=true，覆盖判定据此判 OUT_OF_SCOPE。
            assertFalse(context.isDataSetRecallFailed());
            assertTrue(context.isNoMatchingDataSet());
        }
    }

    @Test
    void legacyModeGenuineEmptyArrayClearsMapInfoWithoutTop1Fallback() {
        DataSetSchema first = new DataSetSchema();
        first.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        DataSetSchema second = new DataSetSchema();
        second.setDataSet(element(2, "企业数据", "company", SchemaElementType.DATASET));
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("杭州的出租车有多少");
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
        // 模拟前置 EmbeddingMapper 写入了无关残留
        context.getMapInfo().setMatchedElements(1L, Collections.singletonList(
                SchemaElementMatch.builder().element(first.getDataSet()).word("杭州")
                        .detectWord("杭州").similarity(0.5).build()));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn("[]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertTrue(context.isNoMatchingDataSet());
            assertFalse(context.isDataSetRecallFailed());
            assertNull(context.getAgentSelectedDataSetIds());
            assertTrue(context.getMapInfo().isEmpty());
        }
    }

    @Test
    void lowScoreOnlyCandidatesAreTreatedAsGenuineNoMatchWithoutFallback() {
        DataSetSchema first = new DataSetSchema();
        first.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        DataSetSchema second = new DataSetSchema();
        second.setDataSet(element(2, "企业数据", "company", SchemaElementType.DATASET));
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("How many taxis are in Hangzhou?");
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn(
                "[{\"dataSetId\":1,\"dataSetName\":\"访问数据\",\"score\":10,\"reason\":\"无明确依据\"}]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertTrue(context.isNoMatchingDataSet());
            assertFalse(context.isDataSetRecallFailed());
            assertTrue(context.getDataSetCandidates().isEmpty());
            assertNull(context.getAgentSelectedDataSetIds());
        }
    }

    @Test
    void multiDatasetRecallFailureSkipsTop1FallbackUnlessRollbackSwitchEnabled() {
        DataSetSchema first = new DataSetSchema();
        first.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        DataSetSchema second = new DataSetSchema();
        second.setDataSet(element(2, "企业数据", "company", SchemaElementType.DATASET));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn("invalid json");

        // 默认关闭回滚开关：多数据集召回失败不伪造 top-1
        QueryNLReq defaultReq = new QueryNLReq();
        defaultReq.setQueryText("销售额");
        ChatQueryContext defaultCtx = new ChatQueryContext(defaultReq);
        defaultCtx.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            new AgentDataSetMapper().doMap(defaultCtx);
            assertTrue(defaultCtx.isDataSetRecallFailed());
            assertFalse(defaultCtx.isNoMatchingDataSet());
            assertNull(defaultCtx.getAgentSelectedDataSetIds());
        }

        // 开启紧急回滚开关：多数据集召回失败恢复回退至首个数据集
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.AGENT_TOP1_FALLBACK_ENABLE))
                .thenReturn("true");
        QueryNLReq rollbackReq = new QueryNLReq();
        rollbackReq.setQueryText("销售额");
        ChatQueryContext rollbackCtx = new ChatQueryContext(rollbackReq);
        rollbackCtx.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            new AgentDataSetMapper().doMap(rollbackCtx);
            assertTrue(rollbackCtx.isDataSetRecallFailed());
            assertFalse(rollbackCtx.isNoMatchingDataSet());
            assertEquals(Collections.singleton(1L), rollbackCtx.getAgentSelectedDataSetIds());
        }
    }

    @Test
    void baseMapperSkipsDownstreamMapperWhenNoMatchingDataSetConfirmed() {
        QueryNLReq req = new QueryNLReq();
        req.setQueryText("杭州有多少辆出租车");
        ChatQueryContext context = new ChatQueryContext(req);
        context.setNoMatchingDataSet(true);
        boolean[] executed = {false};
        BaseMapper downstream = new BaseMapper() {
            @Override
            public void doMap(ChatQueryContext chatQueryContext) {
                executed[0] = true;
            }
        };
        downstream.map(context);
        assertFalse(executed[0]);
    }

    @Test
    void dropsLowScoreNoiseCandidateWhileKeepingRelevantDatasetInMixedQuery() {
        DataSetSchema visits = new DataSetSchema();
        visits.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("超音数数据集")
                .bizName("s2").type(SchemaElementType.DATASET).build());
        DataSetSchema company = new DataSetSchema();
        company.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据集")
                .bizName("CorporateData").type(SchemaElementType.DATASET).build());
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        request.setQueryText("最近7天访问次数是多少？顺便查下杭州有多少辆出租车？");
        request.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Arrays.asList(visits, company)));
        // 模拟前置 EmbeddingMapper 写入了无关数据集 2 的低质残留
        context.getMapInfo().setMatchedElements(2L, Collections.singletonList(
                SchemaElementMatch.builder()
                        .element(SchemaElement.builder().id(20L).dataSetId(2L).name("企业数")
                                .bizName("company_cnt").type(SchemaElementType.METRIC).build())
                        .word("企业").detectWord("企业").similarity(0.55).build()));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn(
                "[{\"dataSetId\":1,\"dataSetName\":\"超音数数据集\",\"score\":85,\"reason\":\"支持访问次数\"},"
                + "{\"dataSetId\":2,\"dataSetName\":\"企业数据集\",\"score\":10,\"reason\":\"语义不匹配\"}]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertFalse(context.isNoMatchingDataSet());
            assertFalse(context.isDataSetRecallFailed());
            assertEquals(1, context.getDataSetCandidates().size());
            assertEquals(1L, context.getDataSetCandidates().get(0).getDataSetId());
            assertEquals(Collections.singleton(1L), context.getAgentSelectedDataSetIds());
            // 被过滤掉的数据集 2 的 mapInfo 残留应同步清理，仅保留有效候选数据集 1
            assertEquals(Collections.singleton(1L), context.getMapInfo().getMatchedDataSetInfos());
        }
    }

    @Test
    void singleDatasetNormalMatchPrunesStaleMapInfoAndAllowsMixedQueryPartialMatchInPrompt() {
        DataSetSchema visits = new DataSetSchema();
        visits.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("超音数数据集")
                .bizName("s2").type(SchemaElementType.DATASET).build());
        DataSetSchema company = new DataSetSchema();
        company.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据集")
                .bizName("CorporateData").type(SchemaElementType.DATASET).build());
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(false);
        request.setQueryText("最近7天访问次数是多少？顺便查下杭州有多少辆出租车？");
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Arrays.asList(visits, company)));
        // 模拟前置 EmbeddingMapper 写入无关数据集 2 残留
        context.getMapInfo().setMatchedElements(2L, Collections.singletonList(
                SchemaElementMatch.builder()
                        .element(SchemaElement.builder().id(20L).dataSetId(2L).name("企业数")
                                .bizName("company_cnt").type(SchemaElementType.METRIC).build())
                        .word("企业").detectWord("企业").similarity(0.55).build()));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        when(model.generate(promptCaptor.capture())).thenReturn(
                "[{\"dataSetId\":1,\"dataSetName\":\"超音数数据集\",\"score\":85,\"reason\":\"支持访问次数\"}]");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            new AgentDataSetMapper().doMap(context);
            assertFalse(context.isNoMatchingDataSet());
            assertEquals(Collections.singleton(1L), context.getAgentSelectedDataSetIds());
            assertEquals(Collections.singleton(1L), context.getMapInfo().getMatchedDataSetInfos());
            String prompt = promptCaptor.getValue();
            assertTrue(prompt.contains("不要因其他子问题无匹配而整体返回 []"));
            assertTrue(prompt.contains("仅当查询中的全部需求在可用数据集中均无相关数据集"));
        }
    }

    @Test
    void failedMappingModelCallLogsExceptionAndPropagates() {
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("query");
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenThrow(new IllegalStateException("model failed"));
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            assertThrows(IllegalStateException.class, () -> new AgentDataSetMapper()
                    .callLLM("{{question}}", Collections.singletonMap("question", "query"),
                            new ChatQueryContext(request)));
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("AgentDataSetMapper"), eq("query"), eq("query"),
                    eq("EXCEPTION: IllegalStateException: model failed"), anyLong()));
        }
    }

    @Test
    void decompositionMappingDoesNotUseThePresetModelWhenConfigurationIsMissing() {
        QueryNLReq request = new QueryNLReq();
        request.setPreserveDataSetCandidates(true);
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            assertThrows(IllegalStateException.class, () -> new AgentDataSetMapper()
                    .callLLM("{{question}}", Collections.singletonMap("question", "query"),
                            new ChatQueryContext(request)));
            provider.verifyNoInteractions();
        }
    }

    @Test
    void resolvesPlannerForChildrenAndLegacyIntentForCandidateRecall() {
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("configured").timeOut(10L).build();
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenReturn("response");
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline =
                        mockStatic(KeyPipelineLogUtils.class, CALLS_REAL_METHODS)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            for (String key : Arrays.asList(QueryNLReq.APP_KEY_QUERY_PLANNER,
                    QueryNLReq.APP_KEY_INTENT_ANALYSIS)) {
                QueryNLReq request = new QueryNLReq();
                request.setDecompositionChild(key.equals(QueryNLReq.APP_KEY_QUERY_PLANNER));
                request.setPreserveDataSetCandidates(key.equals(QueryNLReq.APP_KEY_INTENT_ANALYSIS));
                request.setChatAppConfig(Collections.singletonMap(key,
                        ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
                assertEquals("response", new AgentDataSetMapper().callLLM("{{question}}",
                        Collections.singletonMap("question", "query"), new ChatQueryContext(request)));
            }
            QueryNLReq ordinaryRouting = new QueryNLReq();
            ordinaryRouting.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_PLANNER,
                    ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
            assertEquals("response", new AgentDataSetMapper().callLLM("{{question}}",
                    Collections.singletonMap("question", "query"),
                    new ChatQueryContext(ordinaryRouting)));
            provider.verify(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)), times(3));
            provider.verifyNoMoreInteractions();
        }
    }

    @Test
    void shortCircuitsLlmForDecompositionChildSingleDataSetWhilePreservingContextState() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据集")
                .bizName("CorporateData").type(SchemaElementType.DATASET).build());
        schema.setMetrics(Collections.singleton(SchemaElement.builder().id(9L).dataSetId(2L)
                .name("利润").bizName("profit").type(SchemaElementType.METRIC).build()));
        schema.setDimensions(Collections.singleton(SchemaElement.builder().id(14L).dataSetId(2L)
                .name("品牌名称").bizName("brand_name").type(SchemaElementType.DIMENSION).build()));

        QueryNLReq request = new QueryNLReq();
        request.setQueryText("利润最高的品牌top 3？");
        request.setAgentEnabled(true);
        request.setDecompositionChild(true);
        request.setPreserveDataSetCandidates(false);
        request.setDataSetId(2L);
        request.setDataSetIds(Collections.singleton(2L));

        ChatQueryContext context = new ChatQueryContext(request);
        context.setAgentEnabled(true);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));

        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            new AgentDataSetMapper().doMap(context);

            provider.verifyNoInteractions();
            assertEquals(Collections.singleton(2L), context.getAgentSelectedDataSetIds());
            assertFalse(context.isNoMatchingDataSet());
            assertFalse(context.isDataSetRecallFailed());
            assertEquals(1, context.getSimilarDataSets().size());
            assertEquals(2L, context.getSimilarDataSets().get(0).getDataSet().getDataSetId());
            List<SchemaElementMatch> matches = context.getMapInfo().getMatchedElements(2L);
            assertTrue(matches.stream().anyMatch(m -> m.getElement().getType() == SchemaElementType.DATASET));
            assertTrue(matches.stream().anyMatch(m -> m.getElement().getType() == SchemaElementType.METRIC
                    && "利润".equals(m.getElement().getName())));
        }
    }

    private SchemaElement element(long id, String name, String bizName, SchemaElementType type) {
        return SchemaElement.builder().id(id).dataSetId(1L).name(name).bizName(bizName)
                .type(type).build();
    }
}

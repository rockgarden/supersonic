package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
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

            // 单对象响应无效（dataSetId 不在可用列表）时：遗留流（非 preserve）才回退到兜底候选
            QueryNLReq legacy = new QueryNLReq();
            legacy.setQueryText("利润最高的品牌和访问次数");
            legacy.setChatAppConfig(Collections.singletonMap(QueryNLReq.APP_KEY_QUERY_DECOMPOSE,
                    ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
            ChatQueryContext invalid = new ChatQueryContext(legacy);
            invalid.setSemanticSchema(new SemanticSchema(Arrays.asList(first, second)));
            new AgentDataSetMapper().doMap(invalid);
            assertEquals(Collections.singleton(1L), invalid.getAgentSelectedDataSetIds());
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
            // 真实无匹配：不标记召回失败，覆盖判定据此判 OUT_OF_SCOPE（拦截）而非 UNCERTAIN。
            assertFalse(context.isDataSetRecallFailed());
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

    private SchemaElement element(long id, String name, String bizName, SchemaElementType type) {
        return SchemaElement.builder().id(id).dataSetId(1L).name(name).bizName(bizName)
                .type(type).build();
    }
}

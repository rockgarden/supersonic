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
import org.mockito.MockedStatic;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class AgentDataSetMapperTest {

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
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenAnswer(invocation -> {
                        ChatModelConfig selected = invocation.getArgument(0);
                        assertEquals("model", selected.getModelName());
                        assertEquals(30L, selected.getTimeOut());
                        return model;
                    });
            assertEquals("response", new AgentDataSetMapper().callLLM("{{question}}",
                    Collections.singletonMap("question", "query"), new ChatQueryContext(request)));
            pipeline.verify(() -> KeyPipelineLogUtils.logModelCall(any(Logger.class),
                    eq("AgentDataSetMapper"), eq("query"), eq("query"), eq("response")));
            provider.verify(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)));
            provider.verifyNoMoreInteractions();
        }
        assertEquals(90L, config.getTimeOut());
    }

    @Test
    void failedMappingModelCallDoesNotProduceResponseLog() {
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("query");
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyString())).thenThrow(new IllegalStateException("model failed"));
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            provider.when(ModelProvider::getChatModel).thenReturn(model);
            assertThrows(IllegalStateException.class, () -> new AgentDataSetMapper()
                    .callLLM("{{question}}", Collections.singletonMap("question", "query"),
                            new ChatQueryContext(request)));
            pipeline.verifyNoInteractions();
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

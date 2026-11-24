package com.tencent.supersonic.chat.server.parser;

import com.alibaba.fastjson.JSON;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.util.QueryReqConverter;
import com.tencent.supersonic.common.config.EmbeddingConfig;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum;
import com.tencent.supersonic.common.service.impl.ExemplarServiceImpl;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilter;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.SubQuestionGroup;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.Logger;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NL2SQLParserTest {

    private NL2SQLParser parser;
    private List<DataSetCandidateInfo> candidates;

    @BeforeEach
    void setUp() {
        parser = new NL2SQLParser();
        DataSetCandidateInfo first = new DataSetCandidateInfo();
        first.setDataSetId(10L);
        DataSetCandidateInfo second = new DataSetCandidateInfo();
        second.setDataSetId(20L);
        candidates = Arrays.asList(first, second);
    }

    @Test
    void acceptsAuthorizedDependencyAndLinksItToItsUpstream() {
        candidates.get(0).setDataSetSchema(schemaWithDimension("商店", "store_id"));
        candidates.get(1).setDataSetSchema(schemaWithDimension("商店", "store_id"));
        SubQuestion upstream = subQuestion(1, 10L, "Find store_id");
        SubQuestion dependent = subQuestion(2, 20L, "Find the store_id for {{slot}}");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("store_id");
        List<SubQuestion> subQuestions = Arrays.asList(upstream, dependent);

        assertNull(parser.validateSubQuestions(subQuestions, candidates));

        parser.linkDependentSubQuestions(subQuestions);

        assertEquals(Collections.singletonList(dependent), upstream.getPendingSubQuestions());
    }

    @Test
    void rejectsDatasetsOutsideTheCandidateWhitelist() {
        List<SubQuestion> subQuestions = Collections.singletonList(
                subQuestion(1, 30L, "Count orders"));

        assertNotNull(parser.validateSubQuestions(subQuestions, candidates));
    }

    @Test
    void rejectsForwardDependenciesAndUnboundSlots() {
        SubQuestion forwardDependency = subQuestion(1, 10L, "Find {{slot}}");
        forwardDependency.setDependsOn(2);
        forwardDependency.setDependencySlot("store_id");
        assertNotNull(parser.validateSubQuestions(
                Collections.singletonList(forwardDependency), candidates));

        SubQuestion unboundSlot = subQuestion(1, 10L, "Find {{slot}}");
        assertNotNull(parser.validateSubQuestions(
                Collections.singletonList(unboundSlot), candidates));
    }

    @Test
    void requiresEachFilterToBelongToTheChildDataset() {
        QueryFilter department = new QueryFilter();
        department.setName("部门");
        department.setElementID(5L);
        QueryFilters filters = new QueryFilters();
        filters.setFilters(Collections.singletonList(department));
        DataSetSchema visits = new DataSetSchema();
        visits.setDimensions(Collections.singleton(SchemaElement.builder().id(5L)
                .name("部门").bizName("department").build()));
        DataSetSchema singers = new DataSetSchema();
        singers.setDimensions(Collections.singleton(SchemaElement.builder().id(6L)
                .name("歌手").build()));

        assertNull(parser.validateChildFilters(filters, visits));
        assertTrue(parser.validateChildFilters(filters, singers).contains("部门"));
        department.setOperator(FilterOperatorEnum.SQL_PART);
        assertNotNull(parser.validateChildFilters(filters, visits));
    }

    @Test
    void doesNotLinkAnUnanswerableDependencyForExecution() {
        SubQuestion upstream = subQuestion(1, 10L, "Count orders");
        SubQuestion dependent = subQuestion(2, 20L, "Find {{slot}}");
        dependent.setDependsOn(1);
        dependent.setCannotAnswerReason("筛选条件无法应用于该数据集");

        parser.linkDependentSubQuestions(Arrays.asList(upstream, dependent));

        assertTrue(upstream.getPendingSubQuestions().isEmpty());
    }

    @Test
    void acceptsThreeDatasetsForPageVisitStayTimeAndDepartmentQuestions() {
        DataSetCandidateInfo pageVisits = candidate(10L);
        DataSetCandidateInfo stayTime = candidate(20L);
        DataSetCandidateInfo departments = candidate(30L);
        pageVisits.setDataSetSchema(schemaWithDimension("页面", "page"));
        departments.setDataSetSchema(schemaWithDimension("页面", "page"));
        List<DataSetCandidateInfo> threeCandidates =
                Arrays.asList(pageVisits, stayTime, departments);

        SubQuestion visitSubQuestion =
                subQuestion(1, 10L, "过去7天各页面的访问次数和访问人数");
        SubQuestion staySubQuestion =
                subQuestion(2, 20L, "过去7天各页面的停留时长");
        SubQuestion departmentSubQuestion =
                subQuestion(3, 30L, "列出页面 {{slot}} 对应的用户名");
        departmentSubQuestion.setDependsOn(1);
        departmentSubQuestion.setDependencySlot("page");
        List<SubQuestion> subQuestions =
                Arrays.asList(visitSubQuestion, staySubQuestion, departmentSubQuestion);

        assertNull(parser.validateSubQuestions(subQuestions, threeCandidates));
        parser.linkDependentSubQuestions(subQuestions);
        assertEquals(Collections.singletonList(departmentSubQuestion),
                visitSubQuestion.getPendingSubQuestions());
    }

    @Test
    void rejectsMalformedModelDependencies() {
        for (String value : Arrays.asList("[]", "[1,2]", "\"invalid\"", "1.5")) {
            String output = "[{\"id\":1,\"dataSetId\":10,"
                    + "\"rewrittenQuestion\":\"查询数据\",\"dependsOn\":" + value + "}]";
            assertThrows(RuntimeException.class, () -> JSON.parseArray(output, SubQuestion.class));
        }
    }

    @Test
    void normalizesNumberedPlaceholderAndInfersPageDependencySlot() {
        SubQuestion upstream = subQuestion(1, 10L,
                "查询过去7天访问人数最多的页面");
        SubQuestion dependent = subQuestion(2, 20L,
                "查询页面为 {{1}} 过去7天的停留时长");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("{{1}}");

        parser.normalizeSubQuestions(Arrays.asList(upstream, dependent));

        assertEquals("查询页面为 {{slot}} 过去7天的停留时长",
                dependent.getRewrittenQuestion());
        assertEquals("页面", dependent.getDependencySlot());
    }

    @Test
    void rejectsWrongPlaceholdersAndUnrelatedDependencyFields() {
        candidates.get(0).setDataSetSchema(schemaWithDimension("品牌名称", "brand_name"));
        candidates.get(1).setDataSetSchema(schemaWithDimension("部门", "department"));
        SubQuestion upstream = subQuestion(1, 10L, "按品牌名称统计利润前3名");
        SubQuestion dependent = subQuestion(2, 20L, "统计部门为{{department}}的访问人数");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("品牌名称");
        List<SubQuestion> questions = Arrays.asList(upstream, dependent);
        parser.normalizeSubQuestions(questions);
        assertNotNull(parser.validateSubQuestions(questions, candidates));
        assertEquals("统计部门为{{department}}的访问人数", dependent.getRewrittenQuestion());

        dependent.setRewrittenQuestion("统计部门为{{slot}}的访问人数");
        assertNotNull(parser.validateSubQuestions(questions, candidates));
        dependent.setDependencySlot("不存在的字段");
        assertNotNull(parser.validateSubQuestions(questions, candidates));
        dependent.setRewrittenQuestion("统计部门为{{2}}的访问人数");
        parser.normalizeSubQuestions(questions);
        assertNotNull(parser.validateSubQuestions(questions, candidates));
    }

    @Test
    void rejectsOrphanSlotsAndMissingPlaceholders() {
        SubQuestion upstream = subQuestion(1, 10L, "查询页面");
        upstream.setDependencySlot("页面");
        parser.normalizeSubQuestions(Collections.singletonList(upstream));
        assertNotNull(parser.validateSubQuestions(Collections.singletonList(upstream), candidates));

        upstream.setDependencySlot(null);
        SubQuestion dependent = subQuestion(2, 20L, "查询页面的访问人数");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("页面");
        List<SubQuestion> questions = Arrays.asList(upstream, dependent);
        parser.normalizeSubQuestions(questions);
        assertNotNull(parser.validateSubQuestions(questions, candidates));
    }

    @Test
    void includesDatasetDescriptionWhenPresent() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().name("访问数据")
                .description("页面访问统计").build());
        DataSetCandidateInfo described = candidate(10L);
        described.setDataSetSchema(schema);

        String summary = parser.buildCandidateSummary(Collections.singletonList(described));

        assertTrue(summary.contains("name=访问数据"));
        assertTrue(summary.contains("description=页面访问统计"));

        schema.getDataSet().setDescription(" ");
        assertFalse(parser.buildCandidateSummary(Collections.singletonList(described))
                .contains("description="));
    }

    @Test
    void rendersDefaultDecompositionPromptWithLiteralPlaceholderExamples() {
        String question = "分别查询过去7天各页面的访问次数和访问人数、周杰伦 播放量";
        String text = parser.buildDecomposePrompt(null, question, "数据集描述").text();

        assertTrue(text.contains("用户问题：" + question));
        assertTrue(text.contains("候选数据集：\n数据集描述"));
        assertTrue(text.contains("{{slot}}"));
        assertTrue(text.contains("{{1}}"));
        assertTrue(text.contains("{{2}}"));
    }

    @Test
    void rendersPersistedDecompositionPromptWithNumberedExamples() {
        String instruction = "问题 {{question}} 候选 {{candidate_datasets}} "
                + "使用 {{slot}}，不要使用 {{1}} 或 {{2}}";

        assertEquals("问题 查询问题 候选 数据集描述 使用 {{slot}}，不要使用 {{1}} 或 {{2}}",
                parser.buildDecomposePrompt(instruction, "查询问题", "数据集描述").text());
    }

    @Test
    void reportsWhyDecompositionIsSkipped() {
        ChatParseReq request = ChatParseReq.builder().queryText("问题").build();
        ParseContext context = new ParseContext(request, null);
        Agent agent = new Agent();
        context.setAgent(agent);
        context.setAgentEnabled(true);

        assertEquals("app is not enabled for this agent", parser.decomposeSkipReason(context));
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).build()));
        assertNull(parser.decomposeSkipReason(context));
        request.setDataSetId(1L);
        assertEquals("request specifies a dataset", parser.decomposeSkipReason(context));
        request.setDataSetId(null);
        request.setDecompositionChild(true);
        assertEquals("request is a decomposition child", parser.decomposeSkipReason(context));
    }

    @Test
    void preservesMultipleCandidatesOnlyForDecompositionMapping() {
        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("问题").build(), null);
        Agent agent = new Agent();
        agent.setToolConfig("{\"tools\":[]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).build()));
        context.setAgent(agent);

        assertFalse(QueryReqConverter.buildQueryNLReq(context).isPreserveDataSetCandidates());
        assertTrue(QueryReqConverter.buildDecomposeQueryNLReq(context)
                .isPreserveDataSetCandidates());
        context.getRequest().setDecompositionChild(true);
        assertFalse(QueryReqConverter.buildQueryNLReq(context).isPreserveDataSetCandidates());
    }

    @Test
    void doesNotTreatComplementarySubquestionsAsFeedbackAlternatives() {
        ChatParseResp response = new ChatParseResp(1L);
        response.getSelectedParses().add(new SemanticParseInfo());
        response.getSelectedParses().add(new SemanticParseInfo());
        ParseContext context = new ParseContext(ChatParseReq.builder().build(), response);
        Agent agent = new Agent();
        agent.setEnableFeedback(1);
        context.setAgent(agent);
        assertTrue(context.needFeedback());

        response.getSubQuestionGroups().add(new SubQuestionGroup());
        assertFalse(context.needFeedback());
        response.getSubQuestionGroups().clear();
        context.getRequest().setDecompositionChild(true);
        assertFalse(context.needFeedback());
    }

    @Test
    void decomposesIndependentQuestionsAndParsesEachInItsOwnDataset() {
        String question = "分别查询过去30天访问次数最高的部门top3、周杰伦播放量";
        ChatParseReq request = ChatParseReq.builder().queryText(question).queryId(1L).build();
        ChatParseResp response = new ChatParseResp(1L);
        ParseContext context = new ParseContext(request, response);
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        ChatModelConfig modelConfig = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(modelConfig).build()));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = new DataSetSchema();
            schema.setDataSet(SchemaElement.builder().id(candidate.getDataSetId())
                    .dataSetId(candidate.getDataSetId()).name("dataset").build());
            candidate.setDataSetSchema(schema);
        }

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(
                new MapResp(question, new SchemaMapInfo(), candidates),
                new MapResp(question, new SchemaMapInfo(), candidates),
                new MapResp(question, new SchemaMapInfo(), Collections.singletonList(candidates.get(0))),
                new MapResp(question, new SchemaMapInfo(), candidates),
                new MapResp(question, new SchemaMapInfo(), candidates));
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq child = invocation.getArgument(0);
            SemanticParseInfo parse = new SemanticParseInfo();
            parse.setDataSet(SchemaElement.builder().id(child.getDataSetId())
                    .dataSetId(child.getDataSetId()).name("dataset").build());
            parse.getSqlInfo().setQuerySQL("SELECT 1");
            ParseResp childResponse = new ParseResp(child.getQueryText());
            childResponse.setSelectedParses(Collections.singletonList(parse));
            childResponse.setState(ParseResp.ParseState.COMPLETED);
            return childResponse;
        });
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any())).thenReturn("2");
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(1)).thenReturn("memory");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(anyString(), anyString(), anyInt()))
                .thenReturn(Collections.emptyList());
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("[{\"needs_decompose\": true, \"reason\": \"跨数据集\"}]")),
                Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"过去30天访问次数最高的部门top3\"},"
                        + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"周杰伦播放量\"}]")),
                Response.from(AiMessage.from("[{\"needs_decompose\": true, \"reason\": \"跨数据集\"}]")),
                Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"过去30天访问次数最高的部门top3\"}]")),
                Response.from(AiMessage.from("[{\"needs_decompose\": true, \"reason\": \"跨数据集\"}]")),
                Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"访问次数\"},"
                        + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"播放量\"}]")),
                Response.from(AiMessage.from("[{\"needs_decompose\": true, \"reason\": \"跨数据集\"}]")),
                Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"访问次数\"},"
                        + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"播放量\"}]")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embeddingConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            parser.parse(context);
            ArgumentCaptor<UserMessage> prompt = ArgumentCaptor.forClass(UserMessage.class);
            // 必要性判定 + 拆解计划共两次模型调用，最后一次为拆解计划
            verify(model, times(2)).generate(prompt.capture());
            pipeline.verify(() -> KeyPipelineLogUtils.logModelCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE"), eq(question), eq(prompt.getValue().singleText()),
                    eq("[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"过去30天访问次数最高的部门top3\"},"
                            + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"周杰伦播放量\"}]")));
            ChatParseResp singleResponse = new ChatParseResp(2L);
            ParseContext singleContext = new ParseContext(request, singleResponse);
            singleContext.setAgent(agent);
            singleContext.setAgentEnabled(true);
            parser.parse(singleContext);
            assertTrue(singleResponse.isDecompositionUncertain());
            assertNotNull(singleResponse.getDecompositionWarning());
            assertEquals(true, singleResponse.getSelectedParses().get(0)
                    .getProperties().get("decompositionUncertain"));

            ChatParseReq fallbackRequest = ChatParseReq.builder().queryText(question)
                    .queryId(3L).build();
            ParseContext fallback = new ParseContext(fallbackRequest, new ChatParseResp(3L));
            fallback.setAgent(agent);
            fallback.setAgentEnabled(true);
            parser.parse(fallback);
            assertNotNull(fallback.getResponse().getDecompositionWarning());
            assertNotNull(fallback.getResponse().getSelectedParses().get(0)
                    .getProperties().get("decompositionWarning"));

            QueryFilter unsupported = new QueryFilter();
            unsupported.setName("不存在的筛选字段");
            QueryFilters filters = new QueryFilters();
            filters.setFilters(Collections.singletonList(unsupported));
            ChatParseReq filteredRequest = ChatParseReq.builder().queryText(question)
                    .queryId(4L).queryFilters(filters).build();
            ParseContext filtered = new ParseContext(filteredRequest, new ChatParseResp(4L));
            filtered.setAgent(agent);
            filtered.setAgentEnabled(true);
            parser.parse(filtered);
            assertEquals(ParseResp.ParseState.FAILED, filtered.getResponse().getState());
            assertTrue(filtered.getResponse().getErrorMsg().contains("子问题 1"));
            assertTrue(filtered.getResponse().getErrorMsg().contains("子问题 2"));

            candidates.get(0).getDataSetSchema().setDimensions(Collections.singleton(
                    SchemaElement.builder().id(5L).name("部门").build()));
            unsupported.setName("部门");
            ChatParseReq mixedRequest = ChatParseReq.builder().queryText(question)
                    .queryId(5L).queryFilters(filters).build();
            ParseContext mixed = new ParseContext(mixedRequest, new ChatParseResp(5L));
            mixed.setAgent(agent);
            mixed.setAgentEnabled(true);
            parser.parse(mixed);
            assertEquals("PARTIAL", mixed.getResponse().getDecompositionStatus());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED,
                    mixed.getResponse().getSubQuestionGroups().get(0).getStatus());
            assertEquals(SubQuestionGroup.GroupStatus.FAILED,
                    mixed.getResponse().getSubQuestionGroups().get(1).getStatus());
            assertTrue(mixed.getResponse().getSubQuestionGroups().get(1).getErrorMsg()
                    .contains("部门"));
        }

        ArgumentCaptor<QueryNLReq> mapped = ArgumentCaptor.forClass(QueryNLReq.class);
        verify(service, times(5)).map(mapped.capture());
        assertTrue(mapped.getAllValues().stream().allMatch(QueryNLReq::isPreserveDataSetCandidates));
        ArgumentCaptor<QueryNLReq> children = ArgumentCaptor.forClass(QueryNLReq.class);
        verify(service, times(6)).parse(children.capture());
        assertEquals(Arrays.asList(10L, 20L), Arrays.asList(
                children.getAllValues().get(0).getDataSetId(),
                children.getAllValues().get(1).getDataSetId()));
        assertTrue(children.getAllValues().subList(0, 3).stream()
                .allMatch(QueryNLReq::isDecompositionChild));
        assertTrue(children.getAllValues().stream()
                .noneMatch(QueryNLReq::isPreserveDataSetCandidates));
        assertEquals("SUCCEEDED", response.getDecompositionStatus());
        assertEquals(2, response.getSubQuestionGroups().size());
        assertEquals(2, response.getSelectedParses().size());
    }

    @Test
    void logsRejectedDecompositionResponseButNotModelExceptions() {
        String question = "question";
        ChatParseReq request = ChatParseReq.builder().queryText(question).queryId(1L).build();
        ParseContext context = new ParseContext(request, new ChatParseResp(1L));
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = new DataSetSchema();
            schema.setDataSet(SchemaElement.builder().id(candidate.getDataSetId())
                    .dataSetId(candidate.getDataSetId()).name("dataset").build());
            candidate.setDataSetSchema(schema);
        }
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class)))
                .thenReturn(new MapResp(question, new SchemaMapInfo(), candidates));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(Response.from(AiMessage.from("invalid json")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenThrow(new IllegalStateException("model failed"))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(null);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            // A：必要性=true，拆解返回非法 JSON → tryDecompose 回退，先后记录必要性与拆解
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));
            // B：必要性=true，拆解模型抛异常 → 仅记录必要性，不记录拆解
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));
            // C：必要性=true，拆解返回 null → 记录拆解为 null
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));

            // 三次拆解尝试各记录一次必要性；非法 JSON 与 null 各记录一次拆解
            pipeline.verify(() -> KeyPipelineLogUtils.logModelCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE_NECESSITY"), eq(question), anyString(),
                    eq("{\"needs_decompose\": true}")), times(3));
            pipeline.verify(() -> KeyPipelineLogUtils.logModelCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE"), eq(question), anyString(),
                    eq("invalid json")));
            pipeline.verify(() -> KeyPipelineLogUtils.logModelCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE"), eq(question), anyString(), isNull()));
            pipeline.verifyNoMoreInteractions();
        }
    }

    @Test
    void parsesDecomposeNecessityDecision() {
        // JSON 对象中明确给出 true/false
        assertTrue(Boolean.TRUE.equals(parser.parseNecessityDecision(
                "{\"needs_decompose\": true, \"reason\": \"跨两个数据集需合并\"}")));
        assertTrue(Boolean.FALSE.equals(parser.parseNecessityDecision(
                "{\"needs_decompose\": false, \"reason\": \"单数据集单条SQL即可\"}")));
        // 裸布尔
        assertTrue(Boolean.TRUE.equals(parser.parseNecessityDecision("true")));
        assertTrue(Boolean.FALSE.equals(parser.parseNecessityDecision("false")));
        // 无法解析 / 空
        assertNull(parser.parseNecessityDecision("无法判断"));
        assertNull(parser.parseNecessityDecision("   "));
        assertNull(parser.parseNecessityDecision(null));
    }

    private DataSetCandidateInfo candidate(long dataSetId) {
        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(dataSetId);
        return candidate;
    }

    private DataSetSchema schemaWithDimension(String name, String bizName) {
        DataSetSchema schema = new DataSetSchema();
        schema.setDimensions(Collections.singleton(
                SchemaElement.builder().name(name).bizName(bizName).build()));
        return schema;
    }

    private SubQuestion subQuestion(int id, long dataSetId, String question) {
        SubQuestion subQuestion = new SubQuestion();
        subQuestion.setId(id);
        subQuestion.setDataSetId(dataSetId);
        subQuestion.setRewrittenQuestion(question);
        return subQuestion;
    }
}

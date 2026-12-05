package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.QueryPlan;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.executor.PlainTextExecutor;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.slf4j.MDC;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class QueryPlannerTest {
    @Test
    void childRequestsSkipBothPlanningSteps() {
        AtomicInteger calls = new AtomicInteger();
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").decompositionChild(true).build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> { calls.incrementAndGet(); return false; },
                c -> { calls.incrementAndGet(); return false; }).plan(context);
        assertEquals(QueryPlan.PlanType.SKIPPED, plan.getType());
        assertEquals(0, calls.get());
    }

    @Test
    void returnsPreparedSubquestionsWithoutExecutingThem() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        SubQuestion subQuestion = new SubQuestion();
        subQuestion.setId(1);
        QueryNLReq request = new QueryNLReq();
        QueryPlan plan = new QueryPlanner(c -> false, c -> {
            c.setPlannedSubQuestions(Collections.singletonList(subQuestion));
            c.setPlannedQueryRequest(request);
            return true;
        }).plan(context);
        assertEquals(QueryPlan.PlanType.MULTI_STEP, plan.getType());
        assertSame(request, plan.getQueryRequest());
        assertSame(subQuestion, plan.getSubQuestions().get(0));
        assertFalse(context.isCollectSubQuestions());
    }

    @Test
    void interceptedIntentStopsBeforeDecomposition() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("hello").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> {
            c.getResponse().setBizStatus(IntentDecision.BizStatus.NON_DATA_QUERY);
            return true;
        }, c -> { throw new AssertionError("decomposition must not run"); }).plan(context);
        assertTrue(plan.isIntercepted());
        assertEquals(QueryPlan.PlanType.NON_DATA_QUERY, plan.getType());
    }

    @Test
    void distinguishesConfirmedSingleStepFromFallback() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> false, c -> {
            c.setSingleStep(true);
            return false;
        }).plan(context);
        assertEquals(QueryPlan.PlanType.SINGLE_STEP, plan.getType());
    }

    @Test
    void doesNotPlanTheSameContextTwice() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        AtomicInteger calls = new AtomicInteger();
        QueryPlanner planner = new QueryPlanner(c -> { calls.incrementAndGet(); return false; },
                c -> { calls.incrementAndGet(); return false; });
        planner.plan(context);
        assertEquals(QueryPlan.PlanType.SKIPPED, planner.plan(context).getType());
        assertEquals(2, calls.get());
    }

    @Test
    void plannerInheritsModelButRespectsExplicitPromptOverride() {
        ChatModelConfig model = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        ChatApp main = ChatApp.builder().enable(true).chatModelId(7).chatModelConfig(model).build();
        ChatApp intent = ChatApp.builder().enable(true).prompt("custom {{question}}").build();
        Map<String, ChatApp> config = new HashMap<>();
        config.put(QueryNLReq.APP_KEY_QUERY_PLANNER, main);
        config.put(QueryNLReq.APP_KEY_INTENT_ANALYSIS, intent);
        Agent agent = new Agent();
        agent.setChatAppConfig(config);
        ChatApp effective = QueryPlanner.resolveStepApp(agent, QueryNLReq.APP_KEY_INTENT_ANALYSIS);
        assertEquals(7, effective.getChatModelId());
        assertSame(model, effective.getChatModelConfig());
        assertEquals("custom {{question}}", effective.getPrompt());
        main.setEnable(false);
        assertSame(intent, QueryPlanner.resolveStepApp(agent, QueryNLReq.APP_KEY_INTENT_ANALYSIS));
    }

    @Test
    void preservesBlockedTrueWhenDecompositionRejectsAfterNonBlockedIntent() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> {
            IntentDecision.IntentAnalysisResult intentResult =
                    new IntentDecision.IntentAnalysisResult();
            intentResult.setIntent(IntentDecision.IntentType.DATA_QUERY);
            intentResult.setBlocked(false);
            c.setIntentResult(intentResult);
            return false;
        }, c -> {
            c.getResponse().setBizStatus(IntentDecision.BizStatus.OUT_OF_SCOPE);
            return true;
        }).plan(context);
        assertEquals(QueryPlan.PlanType.OUT_OF_SCOPE, plan.getType());
        assertTrue(plan.isIntercepted());
        assertTrue(plan.isBlocked());
        assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, plan.getDetectedBizStatus());
    }

    @Test
    void intentMapCacheValidatesBothQueryTextAndAuthorizedDataSetIds() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("查营收").build(), new ChatParseResp(1L));
        MapResp mapResp = new MapResp("查营收", new SchemaMapInfo(), Collections.emptyList());
        context.cacheIntentMap(mapResp, "查营收", new HashSet<>(Arrays.asList(10L, 20L)));
        assertTrue(context.matchesIntentMapCache("查营收", new HashSet<>(Arrays.asList(20L, 10L))));
        assertFalse(context.matchesIntentMapCache("查利润", new HashSet<>(Arrays.asList(10L, 20L))));
        assertFalse(context.matchesIntentMapCache("查营收", Collections.singleton(10L)));
    }

    @Test
    void necessityStepHonorsExplicitModelOverrideInLegacyMode() {
        ChatModelConfig decomposeModel = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("decompose-model").timeOut(10L).build();
        ChatModelConfig necessityModel = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("necessity-model").timeOut(10L).build();
        Map<String, ChatApp> config = new HashMap<>();
        config.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE, ChatApp.builder().enable(true)
                .chatModelId(1).chatModelConfig(decomposeModel).build());
        config.put(NL2SQLParser.APP_KEY_DECOMPOSE_NECESSITY, ChatApp.builder().enable(true)
                .chatModelId(2).chatModelConfig(necessityModel).build());
        Agent agent = new Agent();
        agent.setChatAppConfig(config);
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("查营收").build(), new ChatParseResp(1L));
        context.setAgent(agent);

        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(10L);
        candidate.setDataSetName("企业");
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);

        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("{\"needs_decompose\":false}")));
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenAnswer(invocation -> {
                        ChatModelConfig actual = invocation.getArgument(0);
                        assertEquals("necessity-model", actual.getModelName());
                        return mockModel;
                    });
            boolean need = QueryPlanner.checkDecomposeNecessity(new NL2SQLParser(), context,
                    config.get(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE), decomposeModel, "查营收",
                    Collections.singletonList(candidate));
            assertFalse(need);
        }
    }

    @Test
    void boundedModelConfigCapsTimeoutAndRetriesWithoutMutatingSource() {
        ChatModelConfig source = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(60L).maxRetries(3).build();

        ChatModelConfig bounded = QueryPlanner.boundedModelConfig(source, 30L);

        assertNotNull(bounded);
        assertEquals(30L, bounded.getTimeOut());
        assertEquals(2, bounded.getMaxRetries());
        assertEquals(60L, source.getTimeOut());
        assertEquals(3, source.getMaxRetries());

        ChatModelConfig singleAttempt = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).maxRetries(1).build();
        ChatModelConfig boundedSingle = QueryPlanner.boundedModelConfig(singleAttempt, 30L);
        assertNotNull(boundedSingle);
        assertEquals(10L, boundedSingle.getTimeOut());
        assertEquals(1, boundedSingle.getMaxRetries());

        ChatModelConfig nullRetries = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(60L).maxRetries(null).build();
        ChatModelConfig boundedNullRetries = QueryPlanner.boundedModelConfig(nullRetries, 30L);
        assertNotNull(boundedNullRetries);
        assertEquals(2, boundedNullRetries.getMaxRetries());
    }

    @Test
    void intentAnalysisAppliesConfiguredTimeoutAndRetryCap() {
        ChatModelConfig source = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(60L).maxRetries(3).build();
        ChatApp plannerApp = ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(source).intercept(true).build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER, plannerApp));
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("你好").queryId(1L).build(), new ChatParseResp(1L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS))
                .thenReturn("25");
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenAnswer(invocation -> {
                        ChatModelConfig actual = invocation.getArgument(0);
                        assertEquals(25L, actual.getTimeOut());
                        assertEquals(2, actual.getMaxRetries());
                        return mockModel;
                    });
            boolean blocked = QueryPlanner.executeIntentAnalysis(new NL2SQLParser(), context);
            assertTrue(blocked);
            assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY,
                    context.getResponse().getBizStatus());
        }
    }

    @Test
    void resolveIntentAnalysisTimeoutSecondsFallsBackOnInvalidConfig() {
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS))
                .thenReturn("not-a-number");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            assertEquals(NL2SQLParser.MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS,
                    QueryPlanner.resolveIntentAnalysisTimeoutSeconds());
        }
    }

    @Test
    void shouldShortCircuitNecessityCoversMultipleQuestionsDisjointAndSharedDataSets() {
        assertTrue(QueryPlanner.shouldShortCircuitNecessity("问题一？问题二？", null));

        IntentDecision.IntentAnalysisResult disjoint = new IntentDecision.IntentAnalysisResult();
        IntentDecision.RequirementCoverage cov1 = new IntentDecision.RequirementCoverage();
        cov1.setState(IntentDecision.CoverageState.SUPPORTED);
        cov1.setSupportedDataSetIds(Collections.singletonList(1L));
        IntentDecision.RequirementCoverage cov2 = new IntentDecision.RequirementCoverage();
        cov2.setState(IntentDecision.CoverageState.SUPPORTED);
        cov2.setSupportedDataSetIds(Collections.singletonList(2L));
        disjoint.setCoverages(Arrays.asList(cov1, cov2));
        assertTrue(QueryPlanner.shouldShortCircuitNecessity("同时查利润和歌手数", disjoint));

        IntentDecision.IntentAnalysisResult shared = new IntentDecision.IntentAnalysisResult();
        IntentDecision.RequirementCoverage s1 = new IntentDecision.RequirementCoverage();
        s1.setState(IntentDecision.CoverageState.SUPPORTED);
        s1.setSupportedDataSetIds(Arrays.asList(2L, 3L));
        IntentDecision.RequirementCoverage s2 = new IntentDecision.RequirementCoverage();
        s2.setState(IntentDecision.CoverageState.SUPPORTED);
        s2.setSupportedDataSetIds(Collections.singletonList(2L));
        shared.setCoverages(Arrays.asList(s1, s2));
        assertFalse(QueryPlanner.shouldShortCircuitNecessity("对比利润和营收", shared));

        disjoint.setUncertain(true);
        assertFalse(QueryPlanner.shouldShortCircuitNecessity("同时查利润和歌手数", disjoint));
    }

    @Test
    void evaluateMultiRequirementCoverageRunsInParallelWithSkipEmbeddingAndMdcPropagation() {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean("plannerExecutor", Executor.class))
                    .thenReturn(pool);

            CountDownLatch allStarted = new CountDownLatch(3);
            Set<String> observedTraceIds = ConcurrentHashMap.newKeySet();
            List<Boolean> skipFlags = Collections.synchronizedList(new java.util.ArrayList<>());

            ChatLayerService chatLayerService = mock(ChatLayerService.class);
            when(chatLayerService.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
                QueryNLReq req = invocation.getArgument(0);
                skipFlags.add(req.isSkipEmbeddingMapper());
                String trace = MDC.get("traceId");
                if (trace != null) {
                    observedTraceIds.add(trace);
                }
                allStarted.countDown();
                assertTrue(allStarted.await(3, TimeUnit.SECONDS),
                        "All 3 requirement map calls should run concurrently");
                long dsId = req.getQueryText().contains("利润") ? 2L
                        : req.getQueryText().contains("歌手") ? 3L : 1L;
                DataSetCandidateInfo c = new DataSetCandidateInfo();
                c.setDataSetId(dsId);
                c.setDataSetName("ds-" + dsId);
                c.setScore(95.0);
                DataSetSchema schema = new DataSetSchema();
                schema.setDataSet(SchemaElement.builder().id(dsId).dataSetId(dsId)
                        .name("ds-" + dsId).build());
                c.setDataSetSchema(schema);
                return new MapResp(req.getQueryText(), new SchemaMapInfo(),
                        Collections.singletonList(c));
            });

            IntentDecision.IntentAnalysisResult intent = new IntentDecision.IntentAnalysisResult();
            intent.setIntent(IntentDecision.IntentType.DATA_QUERY);
            IntentDecision.Requirement r1 = new IntentDecision.Requirement();
            r1.setId(1);
            r1.setDescription("查询利润");
            IntentDecision.Requirement r2 = new IntentDecision.Requirement();
            r2.setId(2);
            r2.setDescription("统计歌手数");
            IntentDecision.Requirement r3 = new IntentDecision.Requirement();
            r3.setId(3);
            r3.setDescription("查询部门");
            intent.setRequirements(Arrays.asList(r1, r2, r3));

            QueryNLReq queryNLReq = new QueryNLReq();
            queryNLReq.setQueryText("查利润？查歌手数？查部门？");
            queryNLReq.setAgentEnabled(true);
            queryNLReq.setDataSetIds(new HashSet<>(Arrays.asList(1L, 2L, 3L)));

            ParseContext parseContext = new ParseContext(
                    ChatParseReq.builder().queryText(queryNLReq.getQueryText()).build(),
                    new ChatParseResp(1L));

            MDC.put("traceId", "trace-parallel-001");
            try {
                QueryPlanner.evaluateMultiRequirementCoverage(new NL2SQLParser(), parseContext,
                        queryNLReq, queryNLReq.getDataSetIds(), intent, chatLayerService);
            } finally {
                MDC.remove("traceId");
            }

            assertEquals(3, intent.getCoverages().size());
            assertEquals(Collections.singletonList(2L),
                    intent.getCoverages().get(0).getSupportedDataSetIds());
            assertEquals(Collections.singletonList(3L),
                    intent.getCoverages().get(1).getSupportedDataSetIds());
            assertEquals(Collections.singletonList(1L),
                    intent.getCoverages().get(2).getSupportedDataSetIds());
            assertEquals(Arrays.asList(true, true, true), skipFlags);
            assertEquals(Collections.singleton("trace-parallel-001"), observedTraceIds);
            assertTrue(parseContext.getIntentMapResp().isLightweightRouting());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resolveSubQuestionMaxConcurrencyReadsConfigAndFallsBackOnInvalidValues() {
        ParserConfig parserConfig = mock(ParserConfig.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);

            when(parserConfig.getParameterValue(ParserConfig.SUBQUESTION_MAX_CONCURRENCY))
                    .thenReturn("2");
            assertEquals(2, QueryPlanner.resolveSubQuestionMaxConcurrency());

            when(parserConfig.getParameterValue(ParserConfig.SUBQUESTION_MAX_CONCURRENCY))
                    .thenReturn("0");
            assertEquals(QueryPlanner.DEFAULT_SUBQUESTION_MAX_CONCURRENCY,
                    QueryPlanner.resolveSubQuestionMaxConcurrency());

            when(parserConfig.getParameterValue(ParserConfig.SUBQUESTION_MAX_CONCURRENCY))
                    .thenReturn("invalid");
            assertEquals(QueryPlanner.DEFAULT_SUBQUESTION_MAX_CONCURRENCY,
                    QueryPlanner.resolveSubQuestionMaxConcurrency());
        }
    }

    @Test
    void runWithConcurrencyStrictlyCapsInFlightTasksAndPreservesOrder() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            AtomicInteger active = new AtomicInteger(0);
            AtomicInteger maxObserved = new AtomicInteger(0);
            CountDownLatch twoConcurrent = new CountDownLatch(2);
            List<java.util.function.Supplier<Integer>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < 5; i++) {
                final int index = i;
                tasks.add(() -> {
                    int current = active.incrementAndGet();
                    maxObserved.accumulateAndGet(current, Math::max);
                    try {
                        twoConcurrent.countDown();
                        twoConcurrent.await(2, TimeUnit.SECONDS);
                        Thread.sleep(20);
                        return index * 10;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    } finally {
                        active.decrementAndGet();
                    }
                });
            }

            List<Integer> bounded = QueryPlanner.runWithConcurrency(tasks, pool, 2);
            assertEquals(Arrays.asList(0, 10, 20, 30, 40), bounded);
            assertEquals(2, maxObserved.get());

            // maxConcurrency = 1 时严格串行执行，最大并发数必为 1
            AtomicInteger serialMax = new AtomicInteger(0);
            AtomicInteger serialActive = new AtomicInteger(0);
            List<java.util.function.Supplier<Integer>> serialTasks = new java.util.ArrayList<>();
            for (int i = 0; i < 3; i++) {
                final int index = i;
                serialTasks.add(() -> {
                    int current = serialActive.incrementAndGet();
                    serialMax.accumulateAndGet(current, Math::max);
                    try {
                        return index + 1;
                    } finally {
                        serialActive.decrementAndGet();
                    }
                });
            }
            List<Integer> serialResults = QueryPlanner.runWithConcurrency(serialTasks, pool, 1);
            assertEquals(Arrays.asList(1, 2, 3), serialResults);
            assertEquals(1, serialMax.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nonDataQueryRoutesToPlainTextWhenSmallTalkEnabledWithZeroSchemaRecall() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("test").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder()
                .enable(true).chatModelId(2).chatModelConfig(modelConfig).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setName("经营助手");
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(apps);

        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("你能查哪些数据？").queryId(101L).build(),
                new ChatParseResp(101L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"询问助理能力与可查询数据范围\"}")));
        ChatLayerService chatLayerService = mock(ChatLayerService.class);

        NL2SQLParser nl2sqlParser = new NL2SQLParser();
        PlainTextParser plainTextParser = new PlainTextParser();
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            nl2sqlParser.parse(context);
            assertTrue(context.isRouteToPlainText());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertTrue(context.getResponse().getSelectedParses().isEmpty());
            org.mockito.Mockito.verify(chatLayerService, org.mockito.Mockito.never())
                    .map(any(QueryNLReq.class));

            assertTrue(plainTextParser.accept(context));
            plainTextParser.parse(context);
            assertEquals(1, context.getResponse().getSelectedParses().size());
            assertEquals(PlainTextParser.QUERY_MODE,
                    context.getResponse().getSelectedParses().get(0).getQueryMode());
        }
    }

    @Test
    void bypassModeDoesNotRouteToPlainTextEvenWhenSmallTalkEnabled() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("test").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(false).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder()
                .enable(true).chatModelId(2).chatModelConfig(modelConfig).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(apps);

        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("你能查哪些数据？").queryId(102L).build(),
                new ChatParseResp(102L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"询问能力\"}")));

        NL2SQLParser nl2sqlParser = new NL2SQLParser();
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            boolean intercepted = nl2sqlParser.tryIntentAnalysis(context);
            assertFalse(intercepted);
            assertFalse(context.isRouteToPlainText());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
        }
    }

    @Test
    void smallTalkRequiresOwnConfiguredModel() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("planner").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder().enable(true).build());
        Agent agent = new Agent();
        agent.setChatAppConfig(apps);

        assertFalse(QueryPlanner.isSmallTalkEnabled(agent));

        apps.get(PlainTextExecutor.APP_KEY).setChatModelId(2);
        assertTrue(QueryPlanner.isSmallTalkEnabled(agent));
    }
}

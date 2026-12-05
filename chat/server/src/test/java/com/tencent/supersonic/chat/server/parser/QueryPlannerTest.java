package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.QueryPlan;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.agent.Agent;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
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
}

package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.QueryPlan;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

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
}

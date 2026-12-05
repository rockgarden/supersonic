package com.tencent.supersonic.chat.server.executor;

import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.response.QueryResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.parser.PlainTextParser;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class PlainTextExecutorTest {

    @Test
    void executesNamedPromptWithCapabilityContextAndMultiTurnHistory() {
        AgentCapabilityContextBuilder builder = mock(AgentCapabilityContextBuilder.class);
        AgentCapabilityContextBuilder.CapabilityContext capabilityContext =
                AgentCapabilityContextBuilder.CapabilityContext.builder()
                        .agentName("销售分析助手")
                        .agentDescription("负责销售数据问答")
                        .dataScopeSummary("- 数据集：销售主题\n  可查指标（1个）：销售额")
                        .pluginsSummary("无")
                        .examplesSummary("- 查询本月销售额")
                        .build();
        when(builder.build(any(), any(), any())).thenReturn(capabilityContext);

        Agent agent = smallTalkAgent(true, PlainTextExecutor.INSTRUCTION);
        ExecuteContext context = executeContext(agent, "第一个数据集有哪些指标？");

        QueryResp prevTurn = new QueryResp();
        prevTurn.setQuestionId(99L);
        prevTurn.setQueryText("你能查哪些数据集？");
        QueryResult prevResult = new QueryResult();
        prevResult.setQueryState(QueryState.SUCCESS);
        prevResult.setQueryMode(PlainTextParser.QUERY_MODE);
        prevResult.setTextResult("当前支持：1. 销售主题；2. 用户主题");
        prevTurn.setQueryResult(prevResult);

        AgentService agentService = mock(AgentService.class);
        ChatManageService chatManageService = mock(ChatManageService.class);
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(agentService.getAgent(1)).thenReturn(agent);
        when(chatManageService.getChatQueries(10)).thenReturn(Collections.singletonList(prevTurn));
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("销售主题支持查询**销售额**指标。")));

        PlainTextExecutor executor = new PlainTextExecutor(builder);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(AgentService.class)).thenReturn(agentService);
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(chatManageService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            QueryResult result = executor.execute(context);

            assertEquals(QueryState.SUCCESS, result.getQueryState());
            assertEquals(PlainTextParser.QUERY_MODE, result.getQueryMode());
            assertEquals("销售主题支持查询**销售额**指标。", result.getTextResult());

            ArgumentCaptor<UserMessage> captor = ArgumentCaptor.forClass(UserMessage.class);
            org.mockito.Mockito.verify(model).generate(captor.capture());
            String promptText = captor.getValue().singleText();
            assertTrue(promptText.contains("销售分析助手"));
            assertTrue(promptText.contains("可查指标（1个）：销售额"));
            assertTrue(promptText.contains("用户：你能查哪些数据集？"));
            assertTrue(promptText.contains("助理：当前支持：1. 销售主题；2. 用户主题"));
        }
    }

    @Test
    void supportsLegacyPercentFormatCustomPrompt() {
        AgentCapabilityContextBuilder builder = mock(AgentCapabilityContextBuilder.class);
        AgentCapabilityContextBuilder.CapabilityContext capabilityContext =
                AgentCapabilityContextBuilder.CapabilityContext.builder()
                        .agentName("老助手")
                        .agentDescription("描述")
                        .dataScopeSummary("范围")
                        .pluginsSummary("无")
                        .examplesSummary("无")
                        .build();
        when(builder.build(any(), any(), any())).thenReturn(capabilityContext);

        String legacyPrompt = "#History: %s\n#Input: %s\n#Reply:";
        Agent agent = smallTalkAgent(true, legacyPrompt);
        ExecuteContext context = executeContext(agent, "你好");

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("你好，很高兴为你服务")));

        PlainTextExecutor executor = new PlainTextExecutor(builder);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            QueryResult result = executor.execute(context);
            assertEquals("你好，很高兴为你服务", result.getTextResult());
        }
    }

    @Test
    void fallsBackToStructuredSummaryWhenLlmFails() {
        AgentCapabilityContextBuilder builder = new AgentCapabilityContextBuilder();
        Agent agent = smallTalkAgent(true, PlainTextExecutor.INSTRUCTION);
        agent.setName("经营助手");
        agent.setDescription("销售与财务分析");
        agent.setToolConfig("{\"tools\":[]}");
        ExecuteContext context = executeContext(agent, "你能做什么？");

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenThrow(new RuntimeException("timeout"));

        PlainTextExecutor executor = new PlainTextExecutor(builder);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            QueryResult result = executor.execute(context);
            assertEquals(QueryState.SUCCESS, result.getQueryState());
            assertTrue(result.getTextResult().contains("**经营助手**"));
            assertTrue(result.getTextResult().contains("暂未配置可查询的数据集"));
        }
    }

    @Test
    void returnsNullWhenSmallTalkDisabled() {
        Agent agent = smallTalkAgent(false, PlainTextExecutor.INSTRUCTION);
        ExecuteContext context = executeContext(agent, "你好");

        PlainTextExecutor executor = new PlainTextExecutor(new AgentCapabilityContextBuilder());
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            assertNull(executor.execute(context));
        }
    }

    @Test
    void defaultRegisteredSmallTalkAppIsEnabled() {
        new PlainTextExecutor();
        ChatApp registered = ChatAppManager.getApp(PlainTextExecutor.APP_KEY).orElse(null);
        assertTrue(registered != null && registered.isEnable());
    }

    @Test
    void doesNotInheritPlannerModelAndFallsBackWhenOwnModelUnset() {
        ChatModelConfig plannerModel = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000")
                .modelName("planner-model")
                .timeOut(30L)
                .build();
        java.util.Map<String, ChatApp> apps = new java.util.HashMap<>();
        apps.put("QUERY_PLANNER", ChatApp.builder()
                .enable(true).intercept(true).chatModelId(7).chatModelConfig(plannerModel).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder()
                .enable(true).prompt(PlainTextExecutor.INSTRUCTION).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setName("默认开启助手");
        agent.setToolConfig("{\"tools\":[]}");
        agent.setChatAppConfig(apps);

        PlainTextExecutor executor = new PlainTextExecutor(new AgentCapabilityContextBuilder());
        assertNull(executor.resolveModelConfig(apps.get(PlainTextExecutor.APP_KEY)));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            QueryResult fallback = executor.execute(executeContext(agent, "你能做什么？"));
            assertEquals(QueryState.SUCCESS, fallback.getQueryState());
            assertTrue(fallback.getTextResult().contains("**默认开启助手**"));
        }
    }

    private Agent smallTalkAgent(boolean enable, String prompt) {
        Agent agent = new Agent();
        agent.setId(1);
        agent.setName("测试助手");
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000")
                .modelName("test-model")
                .timeOut(60L)
                .build();
        ChatApp app = ChatApp.builder()
                .enable(enable)
                .prompt(prompt)
                .chatModelId(1)
                .chatModelConfig(modelConfig)
                .build();
        agent.setChatAppConfig(Collections.singletonMap(PlainTextExecutor.APP_KEY, app));
        return agent;
    }

    private ExecuteContext executeContext(Agent agent, String queryText) {
        ChatExecuteReq req = new ChatExecuteReq();
        req.setChatId(10);
        req.setQueryId(100L);
        req.setAgentId(agent.getId());
        req.setQueryText(queryText);
        req.setUser(User.getDefaultUser());
        ExecuteContext context = new ExecuteContext(req);
        context.setAgent(agent);
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode(PlainTextParser.QUERY_MODE);
        parseInfo.setId(1);
        context.setParseInfo(parseInfo);
        return context;
    }
}

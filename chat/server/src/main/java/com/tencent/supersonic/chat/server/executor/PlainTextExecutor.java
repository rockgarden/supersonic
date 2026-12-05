package com.tencent.supersonic.chat.server.executor;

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
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.server.utils.ModelConfigHelper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Slf4j
public class PlainTextExecutor implements ChatQueryExecutor {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "SMALL_TALK";
    static final long MAX_SMALL_TALK_TIMEOUT_SECONDS = 30L;
    static final int MAX_SMALL_TALK_RETRIES = 2;
    private static final int HISTORY_TURNS = 3;
    private static final int MAX_HISTORY_ANSWER_CHARS = 300;

    static final String INSTRUCTION = "#角色：你是「{{agent_name}}」，一名专业的数据查询助理。"
            + "\n#助理简介：{{agent_description}}"
            + "\n#可查询数据范围：\n{{data_scope}}"
            + "\n#可用扩展工具：\n{{plugins}}"
            + "\n#示例问题：\n{{examples}}"
            + "\n#能力边界："
            + "\n1. 支持基于上述已配置数据集进行指标统计、趋势分析、明细查询、维度分组与条件筛选，也支持将复杂问题拆解为多步独立查询。"
            + "\n2. 暂不支持跨数据集直接关联（JOIN）计算，不提供外部实时互联网信息。"
            + "\n#回复规则："
            + "\n1. 始终使用与「当前输入」相同的语言回复。"
            + "\n2. 当用户询问你的能力、可查询的数据范围、有哪些数据集/指标/维度/时间粒度或如何提问时，"
            + "严格依据上面的「可查询数据范围」「可用扩展工具」「示例问题」清晰、有条理地作答（可使用 Markdown 列表）。"
            + "\n3. 严禁编造上述信息中未出现的数据集、指标、维度、工具或任何具体数据数值；若未配置数据集则如实说明。"
            + "\n4. 若用户只是问候或提出与数据查询无关的闲聊/请求，请礼貌回应，并简洁说明你的核心数据查询能力及可参考的提问示例，引导用户发起数据查询。"
            + "\n#历史对话：\n{{history_dialogue}}"
            + "\n#当前输入：{{current_input}}"
            + "\n#回复：";

    private final AgentCapabilityContextBuilder capabilityContextBuilder;

    public PlainTextExecutor() {
        this(new AgentCapabilityContextBuilder());
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("闲聊与能力引导")
                .appModule(AppModule.CHAT)
                .description("非数据查询及询问助理能力、可查询数据范围时，结合助理与数据集元数据生成回复")
                .enable(true).build());
    }

    PlainTextExecutor(AgentCapabilityContextBuilder capabilityContextBuilder) {
        this.capabilityContextBuilder = capabilityContextBuilder;
    }

    @Override
    public boolean accept(ExecuteContext executeContext) {
        return executeContext != null && executeContext.getParseInfo() != null
                && PlainTextParser.QUERY_MODE.equals(executeContext.getParseInfo().getQueryMode());
    }

    @Override
    public QueryResult execute(ExecuteContext executeContext) {
        Agent chatAgent = resolveAgent(executeContext);
        if (chatAgent == null || chatAgent.getChatAppConfig() == null) {
            return null;
        }
        ChatApp chatApp = chatAgent.getChatAppConfig().get(APP_KEY);
        if (Objects.isNull(chatApp) || !chatApp.isEnable()) {
            return null;
        }

        String currentInput = executeContext.getRequest() == null ? ""
                : StringUtils.defaultString(executeContext.getRequest().getQueryText());
        String historyDialogue = getHistoryDialogue(executeContext);
        String focusText = StringUtils.isBlank(historyDialogue)
                ? currentInput : currentInput + "\n" + historyDialogue;
        AgentCapabilityContextBuilder.CapabilityContext capabilityContext =
                capabilityContextBuilder.build(chatAgent,
                        executeContext.getRequest() == null ? null : executeContext.getRequest().getUser(),
                        focusText);

        String answer = generateAnswer(chatApp, capabilityContext, historyDialogue, currentInput);
        if (StringUtils.isBlank(answer)) {
            answer = capabilityContextBuilder.buildFallbackAnswer(capabilityContext);
        }

        QueryResult result = new QueryResult();
        result.setQueryState(QueryState.SUCCESS);
        result.setQueryMode(executeContext.getParseInfo().getQueryMode());
        result.setTextResult(answer);
        return result;
    }

    private Agent resolveAgent(ExecuteContext executeContext) {
        Agent contextAgent = executeContext.getAgent();
        if (contextAgent != null && contextAgent.getId() != null) {
            try {
                AgentService agentService = ContextUtils.getBean(AgentService.class);
                if (agentService != null) {
                    Agent fresh = agentService.getAgent(contextAgent.getId());
                    if (fresh != null) {
                        return fresh;
                    }
                }
            } catch (Exception e) {
                log.debug("AgentService unavailable, using executeContext agent: {}", e.getMessage());
            }
        }
        return contextAgent;
    }

    private String generateAnswer(ChatApp chatApp,
            AgentCapabilityContextBuilder.CapabilityContext capabilityContext,
            String historyDialogue, String currentInput) {
        ChatModelConfig modelConfig = resolveModelConfig(chatApp);
        if (!hasValidModelConfig(modelConfig)) {
            log.warn("SMALL_TALK model configuration is missing or incomplete; using fallback answer");
            return null;
        }
        try {
            String template = StringUtils.defaultIfBlank(chatApp.getPrompt(), INSTRUCTION);
            Prompt prompt = buildPrompt(template, capabilityContext, historyDialogue, currentInput);
            ChatLanguageModel chatLanguageModel =
                    ModelProvider.getChatModel(boundedModelConfig(modelConfig));
            long startTime = System.currentTimeMillis();
            Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage());
            String answer = response == null || response.content() == null
                    ? null : response.content().text();
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, APP_KEY,
                    currentInput, prompt.text(), answer, startTime);
            return answer;
        } catch (Exception e) {
            log.warn("SMALL_TALK LLM generation failed; falling back to structured summary", e);
            return null;
        }
    }

    Prompt buildPrompt(String template,
            AgentCapabilityContextBuilder.CapabilityContext capabilityContext,
            String historyDialogue, String currentInput) {
        // 兼容历史数据库中沿用 %s 位置占位符的自定义 SMALL_TALK 模板
        if (template.contains("%s") && !template.contains("{{")) {
            String safeHistory = StringUtils.defaultString(historyDialogue);
            String safeInput = StringUtils.defaultString(currentInput);
            String formatted = String.format(template, safeHistory, safeInput);
            return Prompt.from(formatted);
        }
        Map<String, Object> variables = new HashMap<>();
        variables.put("agent_name", capabilityContext.getAgentName());
        variables.put("agent_description", capabilityContext.getAgentDescription());
        variables.put("data_scope", capabilityContext.getDataScopeSummary());
        variables.put("plugins", capabilityContext.getPluginsSummary());
        variables.put("examples", capabilityContext.getExamplesSummary());
        variables.put("history_dialogue",
                StringUtils.defaultIfBlank(historyDialogue, "无"));
        variables.put("current_input", StringUtils.defaultString(currentInput));
        return PromptTemplate.from(template).apply(variables);
    }

    ChatModelConfig resolveModelConfig(ChatApp chatApp) {
        if (chatApp == null) {
            return null;
        }
        ChatModelConfig modelConfig = chatApp.getChatModelConfig();
        if (hasValidModelConfig(modelConfig)) {
            return modelConfig;
        }
        if (chatApp.getChatModelId() != null) {
            try {
                return ModelConfigHelper.getChatModelConfig(chatApp);
            } catch (Exception e) {
                log.debug("Failed to load ChatModelConfig via ModelConfigHelper: {}", e.getMessage());
            }
        }
        return modelConfig;
    }

    private boolean hasValidModelConfig(ChatModelConfig modelConfig) {
        return modelConfig != null
                && StringUtils.isNotBlank(modelConfig.getProvider())
                && StringUtils.isNotBlank(modelConfig.getBaseUrl())
                && StringUtils.isNotBlank(modelConfig.getModelName());
    }

    private ChatModelConfig boundedModelConfig(ChatModelConfig source) {
        ChatModelConfig bounded = new ChatModelConfig();
        BeanUtils.copyProperties(source, bounded);
        Long timeout = source.getTimeOut();
        bounded.setTimeOut(timeout == null || timeout <= 0
                ? MAX_SMALL_TALK_TIMEOUT_SECONDS
                : Math.min(timeout, MAX_SMALL_TALK_TIMEOUT_SECONDS));
        Integer retries = source.getMaxRetries();
        bounded.setMaxRetries(retries == null || retries <= 0
                ? MAX_SMALL_TALK_RETRIES
                : Math.min(retries, MAX_SMALL_TALK_RETRIES));
        return bounded;
    }

    String getHistoryDialogue(ExecuteContext executeContext) {
        if (executeContext == null || executeContext.getRequest() == null
                || executeContext.getRequest().getChatId() == null) {
            return "";
        }
        List<QueryResp> queryResps = getHistoryQueries(
                executeContext.getRequest().getChatId(),
                executeContext.getRequest().getQueryId(),
                HISTORY_TURNS);
        if (CollectionUtils.isEmpty(queryResps)) {
            return "";
        }
        StringBuilder history = new StringBuilder();
        for (QueryResp resp : queryResps) {
            if (resp == null || StringUtils.isBlank(resp.getQueryText())) {
                continue;
            }
            if (history.length() > 0) {
                history.append("\n");
            }
            history.append("用户：").append(resp.getQueryText().trim());
            String assistantSummary = summarizeHistoryAnswer(resp);
            if (StringUtils.isNotBlank(assistantSummary)) {
                history.append("\n助理：").append(assistantSummary);
            }
        }
        return history.toString();
    }

    private String summarizeHistoryAnswer(QueryResp resp) {
        QueryResult result = resp.getQueryResult();
        if (result != null && PlainTextParser.QUERY_MODE.equals(result.getQueryMode())
                && StringUtils.isNotBlank(result.getTextResult())) {
            String compact = result.getTextResult().replaceAll("\\s+", " ").trim();
            return compact.length() <= MAX_HISTORY_ANSWER_CHARS
                    ? compact : compact.substring(0, MAX_HISTORY_ANSWER_CHARS - 1) + "…";
        }
        if (!CollectionUtils.isEmpty(resp.getParseInfos())) {
            SemanticParseInfo first = resp.getParseInfos().get(0);
            if (first != null && first.getDataSet() != null
                    && StringUtils.isNotBlank(first.getDataSet().getName())) {
                return "已查询数据集「" + first.getDataSet().getName() + "」";
            }
        }
        return "";
    }

    private List<QueryResp> getHistoryQueries(int chatId, Long currentQueryId, int multiNum) {
        try {
            ChatManageService chatManageService = ContextUtils.getBean(ChatManageService.class);
            if (chatManageService == null) {
                return Collections.emptyList();
            }
            List<QueryResp> allQueries = chatManageService.getChatQueries(chatId);
            if (CollectionUtils.isEmpty(allQueries)) {
                return Collections.emptyList();
            }
            List<QueryResp> contextualParseInfoList = allQueries.stream()
                    .filter(Objects::nonNull)
                    .filter(q -> currentQueryId == null || !Objects.equals(currentQueryId, q.getQuestionId()))
                    .filter(q -> Objects.nonNull(q.getQueryResult())
                            && q.getQueryResult().getQueryState() == QueryState.SUCCESS)
                    .collect(Collectors.toList());

            List<QueryResp> contextualList = new ArrayList<>(contextualParseInfoList.subList(0,
                    Math.min(multiNum, contextualParseInfoList.size())));
            Collections.reverse(contextualList);
            return contextualList;
        } catch (Exception e) {
            log.debug("Failed to load history queries for chatId={}: {}", chatId, e.getMessage());
            return Collections.emptyList();
        }
    }
}

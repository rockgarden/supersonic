package com.tencent.supersonic.chat.server.memory;

import com.tencent.supersonic.chat.api.pojo.enums.MemoryReviewResult;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryStatus;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryFilter;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.server.utils.ModelConfigHelper;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Slf4j
public class MemoryReviewTask {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "MEMORY_REVIEW";
    private static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    private static final Pattern OUTPUT_PATTERN = Pattern.compile("opinion=(.*),.*comment=(.*)");

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private AgentService agentService;

    public MemoryReviewTask() {
        ChatAppManager.register(APP_KEY,
                ChatApp.builder().prompt(INSTRUCTION).name("记忆启用评估").appModule(AppModule.CHAT)
                        .description("通过大模型对记忆做正确性评估以决定是否启用").enable(false).build());
    }

    @Scheduled(fixedDelay = 60 * 1000)
    public void review() {
        List<Agent> agentList = agentService.getAgents();
        for (Agent agent : agentList) {
            if (!agent.enableMemoryReview()) {
                continue;
            }
            ChatMemoryFilter chatMemoryFilter =
                    ChatMemoryFilter.builder().agentId(agent.getId()).build();
            memoryService.getMemories(chatMemoryFilter).forEach(memory -> {
                try {
                    processMemory(memory, agent);
                } catch (Exception e) {
                    log.error("Exception occurred while processing memory with id {}: {}",
                            memory.getId(), e.getMessage(), e);
                }
            });
        }
    }

    private void processMemory(ChatMemory m, Agent agent) {
        if (Objects.isNull(agent)) {
            log.warn("Agent id {} not found or memory review disabled", m.getAgentId());
            return;
        }

        // if either LLM or human has reviewed, just return
        if (Objects.nonNull(m.getLlmReviewRet()) || Objects.nonNull(m.getHumanReviewRet())) {
            return;
        }

        ChatApp chatApp = agent.getChatAppConfig().get(APP_KEY);
        if (Objects.isNull(chatApp) || !chatApp.isEnable()) {
            return;
        }

        String agentProfile = agent.getPromptProfile();
        boolean autoDetect = PromptScopeContext.AUTO_PROFILE.equalsIgnoreCase(
                agentProfile == null ? "" : agentProfile.trim());
        String resolvedProfile = autoDetect
                ? SchemaLanguageDetector.detectProfile(
                        m.getDbSchema() == null ? Collections.emptyList()
                                : Collections.singletonList(m.getDbSchema()))
                : agentProfile;
        Prompt prompt;
        try (PromptScopeContext.Scope ignored = PromptScopeContext.open(resolvedProfile, autoDetect)) {
            prompt = createPrompt(m, chatApp.getPrompt());
        }
        String promptStr = prompt.text();

        ChatLanguageModel chatLanguageModel =
                ModelProvider.getChatModel(ModelConfigHelper.getChatModelConfig(chatApp));
        if (Objects.nonNull(chatLanguageModel)) {
            String response = chatLanguageModel.generate(prompt.toUserMessage()).content().text();
            KeyPipelineLogUtils.logModelCall(keyPipelineLog, "MemoryReviewTask", m.getQuestion(),
                    promptStr, response);
            processResponse(response, m);
        } else {
            log.debug("ChatLanguageModel not found for agent:{}", agent.getId());
        }
    }

    Prompt createPrompt(ChatMemory m, String promptTemplate) {
        if (promptTemplate != null && promptTemplate.contains("%s")
                && !promptTemplate.contains("{{")) {
            String formatted = String.format(promptTemplate, m.getQuestion(), m.getDbSchema(),
                    m.getSideInfo(), m.getS2sql());
            return Prompt.from(formatted);
        }
        java.util.Map<String, Object> variables = new java.util.HashMap<>();
        variables.put("question", m.getQuestion() == null ? "" : m.getQuestion());
        variables.put("schema", m.getDbSchema() == null ? "" : m.getDbSchema());
        variables.put("side_info", m.getSideInfo() == null ? "" : m.getSideInfo());
        variables.put("sql", m.getS2sql() == null ? "" : m.getS2sql());
        return PromptRegistry.getInstance()
                .render(APP_KEY, null, promptTemplate, variables)
                .toLangChainPrompt();
    }

    private void processResponse(String response, ChatMemory m) {
        Matcher matcher = OUTPUT_PATTERN.matcher(response);
        if (matcher.find()) {
            m.setLlmReviewRet(MemoryReviewResult.getMemoryReviewResult(matcher.group(1)));
            m.setLlmReviewCmt(matcher.group(2));
            // directly enable memory if the LLM determines it positive
            if (MemoryReviewResult.POSITIVE.equals(m.getLlmReviewRet())) {
                m.setStatus(MemoryStatus.ENABLED);
            }
            ChatMemoryUpdateReq memoryUpdateReq = ChatMemoryUpdateReq.builder().id(m.getId())
                    .status(m.getStatus()).llmReviewRet(m.getLlmReviewRet())
                    .llmReviewCmt(m.getLlmReviewCmt()).build();
            memoryService.updateMemory(memoryUpdateReq, User.getDefaultUser());
        }
    }
}

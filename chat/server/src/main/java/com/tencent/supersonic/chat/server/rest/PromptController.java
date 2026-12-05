package com.tencent.supersonic.chat.server.rest;

import com.tencent.supersonic.auth.api.authentication.utils.UserHolder;
import com.tencent.supersonic.common.config.ChatModel;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.prompt.PromptContractValidator;
import com.tencent.supersonic.common.prompt.PromptDefinition;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptReloadResult;
import com.tencent.supersonic.common.prompt.PromptRenderer;
import com.tencent.supersonic.common.prompt.PromptSource;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.service.ChatModelService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.Data;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/api/chat/prompt")
public class PromptController {

    @Autowired(required = false)
    private PromptRegistry promptRegistry;

    @Autowired(required = false)
    private ChatModelService chatModelService;

    @GetMapping("/catalog")
    public Map<String, Object> catalog(
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(value = "includeTemplate", defaultValue = "false") boolean includeTemplate,
            HttpServletRequest request, HttpServletResponse response) {
        requireAdmin(request, response);
        PromptRegistry registry = resolveRegistry();
        String effectiveProfile =
                StringUtils.isBlank(profile) ? registry.getDefaultProfile() : profile.trim();
        List<PromptDefinition> defs = registry.listCatalog(effectiveProfile);
        List<Map<String, Object>> items = new ArrayList<>(defs.size());
        for (PromptDefinition def : defs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", def.getId());
            item.put("name", def.getName());
            item.put("description", def.getDescription());
            item.put("module", def.getModule());
            item.put("scope", def.getScope());
            item.put("defaultEnable", def.isDefaultEnable());
            item.put("profile", def.getProfile());
            item.put("source", def.getSource());
            item.put("location", def.getLocation());
            item.put("revision", def.getRevision());
            item.put("contentHash", def.getContentHash());
            item.put("fingerprint", def.fingerprint());
            item.put("requiredVariables", def.getRequiredVariables());
            item.put("optionalVariables", def.getOptionalVariables());
            item.put("literalPlaceholders", def.getLiteralPlaceholders());
            item.put("outputContractType", def.getOutputContractType());
            item.put("outputContractSchema", def.getOutputContractSchema());
            if (includeTemplate) {
                item.put("template", def.getTemplate());
            }
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("activeProfile", registry.getDefaultProfile());
        result.put("requestedProfile", effectiveProfile);
        result.put("availableProfiles", new ArrayList<>(registry.getSnapshot().getAvailableProfiles()));
        result.put("loadedAt", registry.getSnapshot().getLoadedAt());
        result.put("debugOverrideEnabled", registry.isDebugOverrideEnabled());
        result.put("prompts", items);
        return result;
    }

    @PostMapping("/preview")
    public PromptPreviewResp preview(@RequestBody PromptPreviewReq req,
            HttpServletRequest request, HttpServletResponse response) {
        requireAdmin(request, response);
        if (req == null || (StringUtils.isBlank(req.getPromptId())
                && StringUtils.isBlank(req.getDraftTemplate()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Either promptId or draftTemplate is required");
        }
        PromptRegistry registry = resolveRegistry();
        String effectiveProfile = StringUtils.isBlank(req.getProfile())
                ? registry.getDefaultProfile() : req.getProfile().trim();
        Map<String, Object> variables =
                req.getVariables() == null ? Collections.emptyMap() : req.getVariables();

        List<String> validationErrors = new ArrayList<>();
        RenderedPrompt rendered;
        if (StringUtils.isNotBlank(req.getDraftTemplate())) {
            Optional<PromptDefinition> base = StringUtils.isBlank(req.getPromptId())
                    ? Optional.empty() : registry.find(req.getPromptId(), effectiveProfile);
            Set<String> literals = base
                    .map(d -> (Set<String>) new LinkedHashSet<>(d.getLiteralPlaceholders()))
                    .orElse(Collections.emptySet());
            if (base.isPresent()) {
                PromptDefinition candidate = base.get().toBuilder()
                        .template(req.getDraftTemplate())
                        .build();
                validationErrors.addAll(PromptContractValidator.validateDefinition(candidate));
            }
            rendered = PromptRenderer.renderCustom(
                    StringUtils.defaultIfBlank(req.getPromptId(), "DRAFT"),
                    effectiveProfile, PromptSource.REQUEST_OVERRIDE,
                    req.getDraftTemplate(), variables, literals);
        } else {
            PromptDefinition def = registry.find(req.getPromptId(), effectiveProfile)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "Prompt not found: " + req.getPromptId()));
            try {
                rendered = PromptRenderer.render(def, variables);
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
            }
        }

        PromptPreviewResp resp = new PromptPreviewResp();
        resp.setPromptId(rendered.getPromptId());
        resp.setProfile(rendered.getProfile());
        resp.setSource(rendered.getSource());
        resp.setLocation(rendered.getLocation());
        resp.setContentHash(rendered.getContentHash());
        resp.setFingerprint(rendered.fingerprint());
        resp.setRenderedText(rendered.getText());
        resp.setEstimatedTokens(rendered.getEstimatedTokens());
        resp.setValidationErrors(validationErrors);

        if (Boolean.TRUE.equals(req.getDryRunLlm())) {
            if (!registry.isDebugOverrideEnabled()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "dryRunLlm requires s2.prompt.debug-override.enabled=true");
            }
            if (req.getChatModelId() == null || chatModelService == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "chatModelId is required for dryRunLlm");
            }
            ChatModel chatModel = chatModelService.getChatModel(req.getChatModelId());
            if (chatModel == null || chatModel.getConfig() == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "ChatModel not found: " + req.getChatModelId());
            }
            ChatLanguageModel model = ModelProvider.getChatModel(chatModel.getConfig());
            long start = System.currentTimeMillis();
            Response<AiMessage> aiResp = model.generate(rendered.toLangChainPrompt().toUserMessage());
            resp.setLlmLatencyMs(System.currentTimeMillis() - start);
            resp.setLlmOutput(aiResp == null || aiResp.content() == null
                    ? null : aiResp.content().text());
        }
        return resp;
    }

    @PostMapping("/reload")
    public PromptReloadResult reload(HttpServletRequest request, HttpServletResponse response) {
        requireAdmin(request, response);
        return resolveRegistry().reload();
    }

    private PromptRegistry resolveRegistry() {
        return promptRegistry != null ? promptRegistry : PromptRegistry.getInstance();
    }

    private void requireAdmin(HttpServletRequest request, HttpServletResponse response) {
        User user = UserHolder.findUser(request, response);
        if (user == null || !user.isSuperAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Super admin permission required");
        }
    }

    @Data
    public static class PromptPreviewReq {
        private String promptId;
        private String profile;
        private String draftTemplate;
        private Map<String, Object> variables;
        private Boolean dryRunLlm;
        private Integer chatModelId;
    }

    @Data
    public static class PromptPreviewResp {
        private String promptId;
        private String profile;
        private PromptSource source;
        private String location;
        private String contentHash;
        private String fingerprint;
        private String renderedText;
        private int estimatedTokens;
        private List<String> validationErrors;
        private String llmOutput;
        private Long llmLatencyMs;
    }
}

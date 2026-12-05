package com.tencent.supersonic.chat.server.util;

import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Resolves an Agent's effective prompt profile for a chat parse/execute request.
 *
 * <p>Supports three modes via {@code agent.visualConfig.promptProfile}:
 * <ul>
 *   <li>blank / null: follow global {@code s2.prompt.profile}</li>
 *   <li>{@code "auto"}: detect language ({@code zh-cn} / {@code en-us}) from target dataset schema
 *       or the Agent's configured datasets, and enable per-dataset refinement downstream</li>
 *   <li>explicit profile name (e.g. {@code "zh-cn"}, {@code "en-us"}): pin Agent to that profile</li>
 * </ul>
 */
@Slf4j
@Component
public class AgentPromptProfileResolver {

    @Autowired(required = false)
    private SemanticLayerService semanticLayerService;

    public PromptScopeContext.Scope openScope(Agent agent, Long targetDataSetId) {
        String configured = agent == null ? null : agent.getPromptProfile();
        if (StringUtils.isBlank(configured)) {
            return PromptScopeContext.open(null, false);
        }
        String trimmed = configured.trim();
        if (PromptScopeContext.AUTO_PROFILE.equalsIgnoreCase(trimmed)) {
            String detected = detectProfileForAgent(agent, targetDataSetId);
            log.info("Resolved Agent promptProfile=auto for agent={} dataSetId={} -> {}",
                    agent == null ? null : agent.getId(), targetDataSetId, detected);
            return PromptScopeContext.open(detected, true);
        }
        log.info("Resolved Agent promptProfile for agent={} -> {}",
                agent == null ? null : agent.getId(), trimmed);
        return PromptScopeContext.open(trimmed, false);
    }

    String detectProfileForAgent(Agent agent, Long targetDataSetId) {
        if (semanticLayerService == null) {
            return null;
        }
        List<String> terms = new ArrayList<>();
        try {
            if (targetDataSetId != null && targetDataSetId > 0) {
                collectSchemaTerms(semanticLayerService.getDataSetSchema(targetDataSetId), terms);
            } else if (agent != null) {
                Set<Long> dataSetIds = agent.getDataSetIds();
                if (!CollectionUtils.isEmpty(dataSetIds)) {
                    if (Agent.containsAllModel(dataSetIds)) {
                        SemanticSchema semanticSchema =
                                semanticLayerService.getSemanticSchema(Collections.emptySet());
                        if (semanticSchema != null) {
                            collectElements(semanticSchema.getDataSets(), terms, 120);
                            collectElements(semanticSchema.getMetrics(), terms, 120);
                            collectElements(semanticSchema.getDimensions(), terms, 120);
                        }
                    } else {
                        for (Long id : dataSetIds) {
                            if (id != null && id > 0) {
                                collectSchemaTerms(semanticLayerService.getDataSetSchema(id), terms);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Failed to inspect dataset schemas for prompt profile auto-detection: {}",
                    e.getMessage());
            return null;
        }
        return SchemaLanguageDetector.detectProfile(terms);
    }

    public static void collectSchemaTerms(DataSetSchema schema, List<String> terms) {
        if (schema == null || terms == null) {
            return;
        }
        if (schema.getDataSet() != null && StringUtils.isNotBlank(schema.getDataSet().getName())) {
            terms.add(schema.getDataSet().getName());
        }
        if (schema.getMetrics() != null) {
            for (SchemaElement metric : schema.getMetrics()) {
                if (metric != null && StringUtils.isNotBlank(metric.getName())) {
                    terms.add(metric.getName());
                }
            }
        }
        if (schema.getDimensions() != null) {
            for (SchemaElement dim : schema.getDimensions()) {
                if (dim != null && StringUtils.isNotBlank(dim.getName())) {
                    terms.add(dim.getName());
                }
            }
        }
    }

    private static void collectElements(List<SchemaElement> elements, List<String> terms,
            int maxTerms) {
        if (elements == null || terms == null) {
            return;
        }
        for (SchemaElement element : elements) {
            if (terms.size() >= maxTerms) {
                return;
            }
            if (element != null && StringUtils.isNotBlank(element.getName())) {
                terms.add(element.getName());
            }
        }
    }
}

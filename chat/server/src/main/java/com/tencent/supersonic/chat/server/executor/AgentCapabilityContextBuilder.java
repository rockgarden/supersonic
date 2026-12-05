package com.tencent.supersonic.chat.server.executor;

import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.agent.AgentToolType;
import com.tencent.supersonic.chat.server.agent.PluginTool;
import com.tencent.supersonic.chat.server.plugin.ChatPlugin;
import com.tencent.supersonic.chat.server.service.PluginService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.TypeEnums;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.response.ItemResp;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 组装助理能力与可查询数据范围的结构化上下文，供 SMALL_TALK（PlainTextExecutor）回答能力/元数据咨询。
 *
 * <p>严格遵循 Agent 授权边界：
 * <ul>
 *   <li>未配置数据集时直接返回空说明，严禁将空集合传入 {@code getSemanticSchema} 触发全库拉取；</li>
 *   <li>配置全部模型（-1L）时按当前用户权限过滤可见数据集并限制数量上限；</li>
 *   <li>明确绑定数据集时复用 {@link SemanticLayerService#getSemanticSchema(Set)} 批量缓存接口，
 *       并在超出字符预算时按“命中的焦点数据集完整展开 + 其余数据集紧凑摘要”分层截断。</li>
 * </ul>
 */
@Slf4j
public class AgentCapabilityContextBuilder {

    static final int MAX_DATA_SCOPE_CHARS = 5000;
    static final int MAX_ALL_MODEL_DATASETS = 20;
    static final int MAX_EXAMPLES = 8;
    static final int COMPACT_TOP_FIELDS = 8;
    static final int MAX_FIELD_DESC_CHARS = 48;

    private static final Comparator<SchemaElement> ELEMENT_ORDER = Comparator
            .comparing((SchemaElement e) -> e.getUseCnt() == null ? 0L : e.getUseCnt(),
                    Comparator.reverseOrder())
            .thenComparing(e -> StringUtils.defaultString(e.getName()));

    @Data
    @Builder
    public static class CapabilityContext {
        private String agentName;
        private String agentDescription;
        private String pluginsSummary;
        private String dataScopeSummary;
        private String examplesSummary;
    }

    public CapabilityContext build(Agent agent, User user, String focusText) {
        String agentName = agent != null && StringUtils.isNotBlank(agent.getName())
                ? agent.getName().trim() : "数据查询助手";
        String agentDescription = agent != null && StringUtils.isNotBlank(agent.getDescription())
                ? agent.getDescription().trim()
                : "专注于基于已配置数据集的指标、维度与筛选条件回答数据问题。";

        String pluginsSummary = buildPluginsSummary(agent);
        String dataScopeSummary = buildDataScopeSummary(agent, user, focusText);
        String examplesSummary = buildExamplesSummary(agent);

        return CapabilityContext.builder()
                .agentName(agentName)
                .agentDescription(agentDescription)
                .pluginsSummary(pluginsSummary)
                .dataScopeSummary(dataScopeSummary)
                .examplesSummary(examplesSummary)
                .build();
    }

    public String buildFallbackAnswer(CapabilityContext context) {
        if (context == null) {
            return "我是数据查询助手，专注于基于现有数据集回答指标、维度与统计分析问题。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("**").append(context.getAgentName()).append("**");
        if (StringUtils.isNotBlank(context.getAgentDescription())) {
            sb.append("：").append(context.getAgentDescription());
        }
        if (StringUtils.isNotBlank(context.getDataScopeSummary())) {
            sb.append("\n\n### 可查询数据范围\n").append(context.getDataScopeSummary());
        }
        if (StringUtils.isNotBlank(context.getPluginsSummary())
                && !"无".equals(context.getPluginsSummary())) {
            sb.append("\n\n### 可用扩展工具\n").append(context.getPluginsSummary());
        }
        if (StringUtils.isNotBlank(context.getExamplesSummary())
                && !"暂无预设示例".equals(context.getExamplesSummary())) {
            sb.append("\n\n### 你可以这样问\n").append(context.getExamplesSummary());
        }
        return sb.toString();
    }

    String buildDataScopeSummary(Agent agent, User user, String focusText) {
        if (agent == null) {
            return "当前助理暂未配置可查询的数据集。";
        }
        Set<Long> rawIds = agent.getDataSetIds(AgentToolType.DATASET);
        if (CollectionUtils.isEmpty(rawIds)) {
            return "当前助理暂未配置可查询的数据集。";
        }

        SemanticLayerService semanticLayerService = getBeanSafely(SemanticLayerService.class);
        if (semanticLayerService == null) {
            return fallbackDatasetIdList(rawIds);
        }

        boolean allModels = Agent.containsAllModel(rawIds);
        Set<Long> targetIds;
        boolean truncatedByAllModelsLimit = false;
        int totalAuthorizedDatasets = 0;

        if (allModels) {
            Set<Long> authorizedIds = resolveAuthorizedDataSetIds(semanticLayerService, user);
            if (CollectionUtils.isEmpty(authorizedIds)) {
                return "本助手支持权限范围内的全部数据集，可基于指标、维度与时间范围进行查询分析。";
            }
            totalAuthorizedDatasets = authorizedIds.size();
            targetIds = authorizedIds.stream()
                    .limit(MAX_ALL_MODEL_DATASETS)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            truncatedByAllModelsLimit = totalAuthorizedDatasets > MAX_ALL_MODEL_DATASETS;
        } else {
            targetIds = rawIds.stream()
                    .filter(Objects::nonNull)
                    .sorted()
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        List<DataSetSchema> schemas = fetchSchemas(semanticLayerService, targetIds);
        if (CollectionUtils.isEmpty(schemas)) {
            return allModels
                    ? "本助手支持权限范围内的全部数据集，可基于指标、维度与时间范围进行查询分析。"
                    : fallbackDatasetIdList(targetIds);
        }

        String formatted = formatSchemasWithBudget(schemas, focusText, MAX_DATA_SCOPE_CHARS);
        if (truncatedByAllModelsLimit) {
            formatted = formatted + "\n（当前权限范围内共 " + totalAuthorizedDatasets
                    + " 个数据集，以上仅展示前 " + MAX_ALL_MODEL_DATASETS + " 个，可指定具体主题进一步询问。）";
        }
        return formatted;
    }

    private List<DataSetSchema> fetchSchemas(SemanticLayerService semanticLayerService,
            Set<Long> targetIds) {
        if (CollectionUtils.isEmpty(targetIds)) {
            return Collections.emptyList();
        }
        try {
            SemanticSchema semanticSchema = semanticLayerService.getSemanticSchema(targetIds);
            if (semanticSchema != null && !CollectionUtils.isEmpty(semanticSchema.getDataSetSchemaMap())) {
                Map<Long, DataSetSchema> schemaMap = semanticSchema.getDataSetSchemaMap();
                return schemaMap.values().stream()
                        .filter(Objects::nonNull)
                        .filter(s -> s.getDataSet() != null)
                        .filter(s -> targetIds.contains(s.getDataSetId()))
                        .sorted(Comparator.comparing(
                                (DataSetSchema s) -> StringUtils.defaultString(s.getDataSet().getName()))
                                .thenComparing(s -> s.getDataSetId() == null ? 0L : s.getDataSetId()))
                        .collect(Collectors.toList());
            }
        } catch (Exception e) {
            log.warn("Failed to batch fetch semantic schema for datasetIds={}", targetIds, e);
        }
        return Collections.emptyList();
    }

    private Set<Long> resolveAuthorizedDataSetIds(SemanticLayerService semanticLayerService,
            User user) {
        if (user == null) {
            return Collections.emptySet();
        }
        try {
            List<ItemResp> tree = semanticLayerService.getDomainDataSetTree(user);
            if (CollectionUtils.isEmpty(tree)) {
                return Collections.emptySet();
            }
            Set<Long> ids = new LinkedHashSet<>();
            collectDataSetIdsFromTree(tree, ids);
            return ids;
        } catch (Exception e) {
            log.warn("Failed to resolve authorized datasets for all-model agent", e);
            return Collections.emptySet();
        }
    }

    private void collectDataSetIdsFromTree(List<ItemResp> nodes, Set<Long> collector) {
        if (CollectionUtils.isEmpty(nodes)) {
            return;
        }
        for (ItemResp node : nodes) {
            if (node == null) {
                continue;
            }
            if (node.getType() == TypeEnums.DATASET && node.getId() != null) {
                collector.add(node.getId());
            }
            if (!CollectionUtils.isEmpty(node.getChildren())) {
                collectDataSetIdsFromTree(node.getChildren(), collector);
            }
        }
    }

    String formatSchemasWithBudget(List<DataSetSchema> schemas, String focusText, int maxChars) {
        StringBuilder full = new StringBuilder();
        for (DataSetSchema schema : schemas) {
            if (full.length() > 0) {
                full.append("\n");
            }
            appendFullSchema(full, schema);
        }
        if (full.length() <= maxChars) {
            return full.toString();
        }

        // 超出字符预算时采用分层策略：用户提问命中的焦点数据集完整展开，其余数据集紧凑展示
        String normalizedFocus = StringUtils.defaultString(focusText).toLowerCase(Locale.ROOT);
        List<DataSetSchema> focused = new ArrayList<>();
        List<DataSetSchema> others = new ArrayList<>();
        for (DataSetSchema schema : schemas) {
            if (isFocusedSchema(schema, normalizedFocus)) {
                focused.add(schema);
            } else {
                others.add(schema);
            }
        }

        StringBuilder tiered = new StringBuilder();
        for (DataSetSchema schema : focused) {
            StringBuilder section = new StringBuilder();
            appendFullSchema(section, schema);
            if (tiered.length() + section.length() + 1 <= maxChars) {
                if (tiered.length() > 0) {
                    tiered.append("\n");
                }
                tiered.append(section);
            } else {
                appendCompactWithinBudget(tiered, schema, maxChars);
            }
        }
        for (DataSetSchema schema : others) {
            appendCompactWithinBudget(tiered, schema, maxChars);
        }
        if (tiered.length() == 0 && !schemas.isEmpty()) {
            StringBuilder first = new StringBuilder();
            appendCompactSchema(first, schemas.get(0));
            return StringUtils.abbreviate(first.toString(), maxChars);
        }
        return tiered.toString();
    }

    private void appendCompactWithinBudget(StringBuilder target, DataSetSchema schema, int maxChars) {
        StringBuilder section = new StringBuilder();
        appendCompactSchema(section, schema);
        int needed = (target.length() > 0 ? 1 : 0) + section.length();
        if (target.length() + needed <= maxChars) {
            if (target.length() > 0) {
                target.append("\n");
            }
            target.append(section);
            return;
        }
        String minimal = "- 数据集：" + safeName(schema.getDataSet());
        int minimalNeeded = (target.length() > 0 ? 1 : 0) + minimal.length();
        if (target.length() + minimalNeeded <= maxChars) {
            if (target.length() > 0) {
                target.append("\n");
            }
            target.append(minimal);
        }
    }

    private boolean isFocusedSchema(DataSetSchema schema, String normalizedFocus) {
        if (StringUtils.isBlank(normalizedFocus) || schema == null || schema.getDataSet() == null) {
            return false;
        }
        SchemaElement ds = schema.getDataSet();
        if (containsNonBlank(normalizedFocus, ds.getName())
                || containsNonBlank(normalizedFocus, ds.getBizName())) {
            return true;
        }
        if (!CollectionUtils.isEmpty(ds.getAlias())) {
            for (String alias : ds.getAlias()) {
                if (containsNonBlank(normalizedFocus, alias)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean containsNonBlank(String haystackLower, String needle) {
        if (StringUtils.isBlank(needle)) {
            return false;
        }
        String trimmed = needle.trim().toLowerCase(Locale.ROOT);
        return trimmed.length() >= 2 && haystackLower.contains(trimmed);
    }

    private void appendFullSchema(StringBuilder sb, DataSetSchema schema) {
        SchemaElement ds = schema.getDataSet();
        sb.append("- 数据集：").append(safeName(ds));
        if (ds != null && StringUtils.isNotBlank(ds.getDescription())) {
            sb.append("（").append(ds.getDescription().trim()).append("）");
        }
        SchemaElement partitionDim = schema.getPartitionDimension();
        if (partitionDim != null && StringUtils.isNotBlank(partitionDim.getName())) {
            sb.append("\n  时间字段：").append(partitionDim.getName());
            String format = schema.getPartitionTimeFormat();
            if (StringUtils.isNotBlank(format)) {
                sb.append("（格式 ").append(format).append("）");
            }
        }
        List<SchemaElement> metrics = sortElements(schema.getMetrics());
        if (!metrics.isEmpty()) {
            sb.append("\n  可查指标（").append(metrics.size()).append("个）：")
                    .append(metrics.stream().map(this::formatElementDetail)
                            .collect(Collectors.joining("；")));
        }
        List<SchemaElement> dimensions = sortElements(schema.getDimensions());
        if (!dimensions.isEmpty()) {
            sb.append("\n  可查维度（").append(dimensions.size()).append("个）：")
                    .append(dimensions.stream().map(this::formatElementDetail)
                            .collect(Collectors.joining("；")));
        }
        List<SchemaElement> terms = sortElements(schema.getTerms());
        if (!terms.isEmpty()) {
            sb.append("\n  业务术语：")
                    .append(terms.stream().map(this::formatElementDetail)
                            .collect(Collectors.joining("；")));
        }
    }

    private void appendCompactSchema(StringBuilder sb, DataSetSchema schema) {
        SchemaElement ds = schema.getDataSet();
        sb.append("- 数据集：").append(safeName(ds));
        if (ds != null && StringUtils.isNotBlank(ds.getDescription())) {
            sb.append("（").append(truncate(ds.getDescription().trim(), 80)).append("）");
        }
        List<SchemaElement> metrics = sortElements(schema.getMetrics());
        if (!metrics.isEmpty()) {
            sb.append("\n  核心指标（共").append(metrics.size()).append("个）：")
                    .append(formatCompactNames(metrics, COMPACT_TOP_FIELDS));
        }
        List<SchemaElement> dimensions = sortElements(schema.getDimensions());
        if (!dimensions.isEmpty()) {
            sb.append("\n  核心维度（共").append(dimensions.size()).append("个）：")
                    .append(formatCompactNames(dimensions, COMPACT_TOP_FIELDS));
        }
    }

    private String formatCompactNames(List<SchemaElement> elements, int limit) {
        String joined = elements.stream()
                .limit(limit)
                .map(SchemaElement::getName)
                .filter(StringUtils::isNotBlank)
                .collect(Collectors.joining("、"));
        return elements.size() > limit ? joined + " 等" : joined;
    }

    private List<SchemaElement> sortElements(Collection<SchemaElement> elements) {
        if (CollectionUtils.isEmpty(elements)) {
            return Collections.emptyList();
        }
        return elements.stream()
                .filter(Objects::nonNull)
                .filter(e -> StringUtils.isNotBlank(e.getName()))
                .sorted(ELEMENT_ORDER)
                .collect(Collectors.toList());
    }

    private String formatElementDetail(SchemaElement element) {
        StringBuilder sb = new StringBuilder(element.getName().trim());
        List<String> extras = new ArrayList<>();
        if (StringUtils.isNotBlank(element.getUnit())) {
            extras.add("单位:" + element.getUnit().trim());
        }
        if (!CollectionUtils.isEmpty(element.getAlias())) {
            String aliases = element.getAlias().stream()
                    .filter(StringUtils::isNotBlank)
                    .map(String::trim)
                    .limit(3)
                    .collect(Collectors.joining("/"));
            if (StringUtils.isNotBlank(aliases)) {
                extras.add("别名:" + aliases);
            }
        }
        if (StringUtils.isNotBlank(element.getDescription())) {
            extras.add(truncate(element.getDescription().trim(), MAX_FIELD_DESC_CHARS));
        }
        if (!extras.isEmpty()) {
            sb.append("（").append(String.join("，", extras)).append("）");
        }
        return sb.toString();
    }

    private String buildPluginsSummary(Agent agent) {
        if (agent == null || !agent.containsPluginTool()) {
            return "无";
        }
        List<String> rawPluginTools = agent.getTools(AgentToolType.PLUGIN);
        if (CollectionUtils.isEmpty(rawPluginTools)) {
            return "无";
        }
        Set<Long> pluginIds = new LinkedHashSet<>();
        for (String toolJson : rawPluginTools) {
            try {
                PluginTool tool = JSONObject.parseObject(toolJson, PluginTool.class);
                if (tool != null && !CollectionUtils.isEmpty(tool.getPlugins())) {
                    pluginIds.addAll(tool.getPlugins());
                }
            } catch (Exception e) {
                log.debug("Failed to parse plugin tool config: {}", toolJson, e);
            }
        }
        if (pluginIds.isEmpty()) {
            return "无";
        }
        PluginService pluginService = getBeanSafely(PluginService.class);
        if (pluginService == null) {
            return "无";
        }
        try {
            List<ChatPlugin> plugins = pluginService.getPluginList();
            if (CollectionUtils.isEmpty(plugins)) {
                return "无";
            }
            List<String> lines = plugins.stream()
                    .filter(Objects::nonNull)
                    .filter(p -> p.getId() != null && pluginIds.contains(p.getId()))
                    .map(p -> {
                        String desc = StringUtils.defaultIfBlank(p.getPattern(), p.getComment());
                        return StringUtils.isNotBlank(desc)
                                ? "- " + p.getName() + "：" + truncate(desc.trim(), 100)
                                : "- " + p.getName();
                    })
                    .collect(Collectors.toList());
            return lines.isEmpty() ? "无" : String.join("\n", lines);
        } catch (Exception e) {
            log.warn("Failed to load plugin metadata for agent={}", agent.getId(), e);
            return "无";
        }
    }

    private String buildExamplesSummary(Agent agent) {
        if (agent == null || CollectionUtils.isEmpty(agent.getExamples())) {
            return "暂无预设示例";
        }
        List<String> examples = agent.getExamples().stream()
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .limit(MAX_EXAMPLES)
                .map(ex -> "- " + ex)
                .collect(Collectors.toList());
        return examples.isEmpty() ? "暂无预设示例" : String.join("\n", examples);
    }

    private String fallbackDatasetIdList(Set<Long> dataSetIds) {
        if (Agent.containsAllModel(dataSetIds)) {
            return "本助手支持权限范围内的全部数据集，可基于指标、维度与时间范围进行查询分析。";
        }
        String joined = dataSetIds.stream()
                .filter(Objects::nonNull)
                .sorted()
                .map(id -> "数据集 " + id)
                .collect(Collectors.joining("、"));
        return StringUtils.isBlank(joined) ? "当前助理暂未配置可查询的数据集。" : "支持的数据集：" + joined;
    }

    private String safeName(SchemaElement element) {
        if (element == null) {
            return "未命名数据集";
        }
        return StringUtils.defaultIfBlank(element.getName(),
                element.getDataSetId() == null ? "未命名数据集" : "数据集 " + element.getDataSetId());
    }

    private String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, Math.max(0, maxLen - 1)) + "…";
    }

    private <T> T getBeanSafely(Class<T> clazz) {
        try {
            return ContextUtils.getBean(clazz);
        } catch (Exception e) {
            log.debug("Bean {} unavailable: {}", clazz.getSimpleName(), e.getMessage());
            return null;
        }
    }
}

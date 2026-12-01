package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaItem;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Lightweight S2SQL column validator used inside LLMSqlParser to detect hallucinated or translated
 * column names early and build concise correction feedback for local retry.
 */
@Slf4j
public class S2SqlSchemaValidator {

    private static final int MAX_FEEDBACK_COLUMNS = 50;

    private S2SqlSchemaValidator() {
    }

    @Data
    @AllArgsConstructor
    public static class ValidationResult {
        private boolean valid;
        private List<String> unmatchedFields;

        public static ValidationResult ok() {
            return new ValidationResult(true, Collections.emptyList());
        }

        public static ValidationResult invalid(List<String> unmatchedFields) {
            return new ValidationResult(false, unmatchedFields);
        }
    }

    public static ValidationResult validate(String sql, DataSetSchema dataSetSchema) {
        return validate(sql, dataSetSchema, false);
    }

    public static ValidationResult validate(String sql, DataSetSchema dataSetSchema,
            boolean allowAbbreviationVariants) {
        if (StringUtils.isBlank(sql) || Objects.isNull(dataSetSchema)) {
            return ValidationResult.ok();
        }
        List<SchemaElement> allElements = collectSchemaElements(dataSetSchema);
        if (allElements.isEmpty()) {
            return ValidationResult.ok();
        }

        List<String> effectiveFields;
        try {
            List<String> queryFields = SqlSelectHelper.getAllSelectFields(sql);
            if (CollectionUtils.isEmpty(queryFields)) {
                return ValidationResult.ok();
            }
            Set<String> queryAliases = SqlSelectHelper.getAliasFields(sql).stream()
                    .map(SqlSelectHelper::normalizeIdentifier)
                    .collect(Collectors.toSet());
            Set<String> pureAliases = new HashSet<>(queryAliases);
            pureAliases.removeAll(queryFields);
            effectiveFields = new ArrayList<>(queryFields);
            effectiveFields.removeAll(pureAliases);
        } catch (Exception e) {
            log.warn("Skip S2SQL schema validation due to SQL parse error: {}, sql: {}",
                    e.getMessage(), StringUtils.normalizeSpace(sql));
            return ValidationResult.ok();
        }

        if (effectiveFields.isEmpty()) {
            return ValidationResult.ok();
        }

        Set<String> validNames = buildValidCandidateNames(allElements, allowAbbreviationVariants);
        Set<String> unmatchedFields = new LinkedHashSet<>();
        for (String field : effectiveFields) {
            String normalized = SqlSelectHelper.normalizeIdentifier(field);
            if (StringUtils.isBlank(normalized) || "*".equals(normalized)) {
                continue;
            }
            if (!validNames.contains(normalized)) {
                unmatchedFields.add(normalized);
            }
        }
        if (unmatchedFields.isEmpty()) {
            return ValidationResult.ok();
        }
        return ValidationResult.invalid(new ArrayList<>(unmatchedFields));
    }

    public static String buildRetryFeedback(String failedSql, List<String> unmatchedFields,
            LLMReq llmReq) {
        StringBuilder feedback = new StringBuilder();
        feedback.append("[Retry Correction Feedback] Your previous SQL used invalid column(s) not found in Schema: ")
                .append(unmatchedFields)
                .append(".");
        if (StringUtils.isNotBlank(failedSql)) {
            feedback.append(" Previous SQL: ")
                    .append(StringUtils.normalizeSpace(failedSql))
                    .append(".");
        }
        feedback.append(" Please regenerate the SQL using ONLY the exact standard table and column names from `Schema` ")
                .append("(NEVER translate Chinese/non-English column or table names into English; ")
                .append("ALWAYS wrap non-ASCII identifiers in backticks).");

        List<String> availableColumns = extractAvailableStandardColumns(llmReq);
        if (!availableColumns.isEmpty()) {
            String formattedColumns = availableColumns.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining(", "));
            feedback.append(" Available standard columns: [").append(formattedColumns).append("].");
        }
        return feedback.toString();
    }

    private static List<SchemaElement> collectSchemaElements(DataSetSchema dataSetSchema) {
        List<SchemaElement> allElements = new ArrayList<>();
        if (CollectionUtils.isNotEmpty(dataSetSchema.getMetrics())) {
            allElements.addAll(dataSetSchema.getMetrics());
        }
        if (CollectionUtils.isNotEmpty(dataSetSchema.getDimensions())) {
            allElements.addAll(dataSetSchema.getDimensions());
        }
        if (CollectionUtils.isNotEmpty(dataSetSchema.getTags())) {
            allElements.addAll(dataSetSchema.getTags());
        }
        return allElements;
    }

    private static Set<String> buildValidCandidateNames(List<SchemaElement> elements,
            boolean allowAbbreviationVariants) {
        Set<String> validNames = new HashSet<>();
        Map<String, Set<String>> abbreviationToStandards = new HashMap<>();

        for (SchemaElement element : elements) {
            if (Objects.isNull(element)) {
                continue;
            }
            String standardName = element.getName();
            if (StringUtils.isNotBlank(standardName)) {
                validNames.add(standardName);
                validNames.addAll(SchemaItem.generateVariants(standardName));
                if (allowAbbreviationVariants) {
                    addAbbreviationVariants(standardName, standardName, abbreviationToStandards);
                }
            }
            if (StringUtils.isNotBlank(element.getBizName())) {
                validNames.add(element.getBizName());
            }
            if (CollectionUtils.isNotEmpty(element.getAlias())) {
                for (String alias : element.getAlias()) {
                    if (StringUtils.isBlank(alias)) {
                        continue;
                    }
                    validNames.add(alias);
                    validNames.add(alias.replaceAll("[,;，；]+$", ""));
                    List<String> aliasList = SchemaItem.getAliasList(alias);
                    for (String sub : aliasList) {
                        String trimmed = sub == null ? null : sub.trim();
                        if (StringUtils.isNotBlank(trimmed)) {
                            validNames.add(trimmed);
                            validNames.addAll(SchemaItem.generateVariants(trimmed));
                            if (allowAbbreviationVariants && StringUtils.isNotBlank(standardName)) {
                                addAbbreviationVariants(trimmed, standardName,
                                        abbreviationToStandards);
                            }
                        }
                    }
                }
                if (element.getAlias().size() > 1) {
                    String joinedComma = String.join(",", element.getAlias());
                    validNames.add(joinedComma);
                    validNames.add(joinedComma + ",");
                    String joinedSemi = String.join(";", element.getAlias());
                    validNames.add(joinedSemi);
                    validNames.add(joinedSemi + ";");
                }
            }
        }

        if (allowAbbreviationVariants) {
            abbreviationToStandards.forEach((variant, standardSet) -> {
                if (standardSet.size() == 1) {
                    validNames.add(variant);
                }
            });
        }
        return validNames;
    }

    private static void addAbbreviationVariants(String text, String standardName,
            Map<String, Set<String>> abbreviationToStandards) {
        Set<String> variants = SchemaItem.generateAbbreviationVariants(text);
        for (String variant : variants) {
            if (StringUtils.isNotBlank(variant)) {
                abbreviationToStandards.computeIfAbsent(variant, k -> new HashSet<>())
                        .add(standardName);
            }
        }
    }

    private static List<String> extractAvailableStandardColumns(LLMReq llmReq) {
        if (Objects.isNull(llmReq) || Objects.isNull(llmReq.getSchema())) {
            return Collections.emptyList();
        }
        Set<String> names = new LinkedHashSet<>();
        if (CollectionUtils.isNotEmpty(llmReq.getSchema().getMetrics())) {
            for (SchemaElement metric : llmReq.getSchema().getMetrics()) {
                if (metric != null && StringUtils.isNotBlank(metric.getName())) {
                    names.add(metric.getName());
                }
            }
        }
        if (CollectionUtils.isNotEmpty(llmReq.getSchema().getDimensions())) {
            for (SchemaElement dimension : llmReq.getSchema().getDimensions()) {
                if (dimension != null && StringUtils.isNotBlank(dimension.getName())) {
                    names.add(dimension.getName());
                }
            }
        }
        if (names.size() > MAX_FEEDBACK_COLUMNS) {
            return new ArrayList<>(names).subList(0, MAX_FEEDBACK_COLUMNS);
        }
        return new ArrayList<>(names);
    }
}

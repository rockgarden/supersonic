package com.tencent.supersonic.common.prompt;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates prompt template contracts: metadata completeness, placeholder declarations,
 * and cross-profile variable compatibility.
 */
public final class PromptContractValidator {

    static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{([^{}]+)\\}\\}");

    private PromptContractValidator() {
    }

    public static Set<String> extractPlaceholders(String template) {
        Set<String> result = new LinkedHashSet<>();
        if (StringUtils.isBlank(template)) {
            return result;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        while (matcher.find()) {
            result.add(matcher.group(1).trim());
        }
        return result;
    }

    public static List<String> validateDefinition(PromptDefinition definition) {
        List<String> errors = new ArrayList<>();
        if (definition == null) {
            errors.add("Prompt definition is null");
            return errors;
        }
        String label = StringUtils.defaultIfBlank(definition.getLocation(), definition.getId());
        if (StringUtils.isBlank(definition.getId())) {
            errors.add("Missing required front-matter field 'id' in " + label);
        }
        if (StringUtils.isBlank(definition.getTemplate())) {
            errors.add("Empty prompt template body in " + label);
            return errors;
        }
        if (definition.getRevision() < 1) {
            errors.add("Revision must be >= 1 in " + label);
        }

        Set<String> required = new LinkedHashSet<>(safeList(definition.getRequiredVariables()));
        Set<String> optional = new LinkedHashSet<>(safeList(definition.getOptionalVariables()));
        Set<String> literals = new LinkedHashSet<>(safeList(definition.getLiteralPlaceholders()));

        for (String v : required) {
            if (optional.contains(v) || literals.contains(v)) {
                errors.add("Variable '" + v + "' is declared in multiple groups in " + label);
            }
        }
        for (String v : optional) {
            if (literals.contains(v)) {
                errors.add("Variable '" + v + "' is declared in both optional and literals in " + label);
            }
        }

        Set<String> declared = new LinkedHashSet<>();
        declared.addAll(required);
        declared.addAll(optional);
        declared.addAll(literals);

        Set<String> found = extractPlaceholders(definition.getTemplate());
        for (String placeholder : found) {
            if (!declared.contains(placeholder)) {
                errors.add("Undeclared placeholder '{{" + placeholder + "}}' in " + label);
            }
        }
        for (String req : required) {
            if (!found.contains(req)) {
                errors.add("Declared required variable '{{" + req
                        + "}}' is missing from template body in " + label);
            }
        }
        return errors;
    }

    /**
     * Ensures a profile variant does not require variables that the default contract doesn't provide.
     */
    public static List<String> validateProfileCompatibility(PromptDefinition baseDefault,
            PromptDefinition profileDef) {
        List<String> errors = new ArrayList<>();
        if (baseDefault == null || profileDef == null) {
            return errors;
        }
        Set<String> allowedByDefault = new LinkedHashSet<>();
        allowedByDefault.addAll(safeList(baseDefault.getRequiredVariables()));
        allowedByDefault.addAll(safeList(baseDefault.getOptionalVariables()));

        for (String req : safeList(profileDef.getRequiredVariables())) {
            if (!allowedByDefault.contains(req)) {
                errors.add("Profile '" + profileDef.getProfile() + "' prompt '" + profileDef.getId()
                        + "' requires variable '" + req
                        + "' not declared in default contract (" + profileDef.getLocation() + ")");
            }
        }
        return errors;
    }

    private static List<String> safeList(List<String> list) {
        return list == null ? List.of() : list;
    }
}

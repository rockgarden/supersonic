package com.tencent.supersonic.common.prompt;

import org.apache.commons.lang3.StringUtils;

import java.util.Collection;

/**
 * Lightweight, deterministic language detector for dataset schema metadata (dataset names,
 * metric names, dimension names). Maps CJK-dominant schemas to {@code zh-cn} and Latin-dominant
 * schemas to {@code en-us}.
 */
public final class SchemaLanguageDetector {

    public static final String PROFILE_ZH_CN = "zh-cn";
    public static final String PROFILE_EN_US = "en-us";

    /**
     * Chinese BI schemas often mix CJK names with ASCII abbreviations (e.g. PV, UV, GMV, SKU),
     * so a 15% CJK share among letter/ideograph characters reliably indicates a Chinese schema.
     */
    private static final double CJK_RATIO_THRESHOLD = 0.15;

    private SchemaLanguageDetector() {
    }

    public static String detectProfile(Collection<String> schemaTerms) {
        if (schemaTerms == null || schemaTerms.isEmpty()) {
            return null;
        }
        int cjkCount = 0;
        int latinCount = 0;
        for (String term : schemaTerms) {
            if (StringUtils.isBlank(term)) {
                continue;
            }
            for (int i = 0; i < term.length(); i++) {
                char ch = term.charAt(i);
                if (isCjk(ch)) {
                    cjkCount++;
                } else if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) {
                    latinCount++;
                }
            }
        }
        int total = cjkCount + latinCount;
        if (total == 0) {
            return null;
        }
        double cjkRatio = (double) cjkCount / total;
        return cjkCount > 0 && cjkRatio >= CJK_RATIO_THRESHOLD ? PROFILE_ZH_CN : PROFILE_EN_US;
    }

    private static boolean isCjk(char ch) {
        return (ch >= 0x4E00 && ch <= 0x9FFF)
                || (ch >= 0x3400 && ch <= 0x4DBF)
                || (ch >= 0xF900 && ch <= 0xFAFF);
    }
}

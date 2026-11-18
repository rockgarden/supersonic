package com.tencent.supersonic.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Sql 替换相关阈值配置。
 *
 * <ul>
 *   <li>columnThreshold: 列名/字段名替换（getReplaceValue，严格路径）的相似度阈值。
 *       列名替换期望精确，建议设置较高值（如 0.8）。
 *   <li>fuzzyThreshold: WHERE 维度取值替换（getFuzzyReplaceValue，模糊路径）的相似度阈值。
 *       该路径用于「维度取值 - 技术名」映射（如 深圳 市 - sz），可保留较低值（如 0.5）。
 * </ul>
 *
 * 配置项示例（application.yaml）:
 * <pre>
 * supersonic:
 *   replace:
 *     column-threshold: 0.8
 *     fuzzy-threshold: 0.5
 * </pre>
 *
 * 说明：官方 Spring Boot 绑定支持形如 columnThreshold / column-threshold 的宽松格式（relaxed binding）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "supersonic.replace")
public class SqlReplaceConfig {

    /** 列名/字段名严格替换阈值（默认 0.8） */
    private double columnThreshold = 0.8;

    /** WHERE 维度取值模糊替换阈值（默认 0.5） */
    private double fuzzyThreshold = 0.5;

    private static final double DEFAULT_COLUMN_THRESHOLD = 0.8;
    private static final double DEFAULT_FUZZY_THRESHOLD = 0.5;

    public static double defaultColumnThreshold() {
        return DEFAULT_COLUMN_THRESHOLD;
    }

    public static double defaultFuzzyThreshold() {
        return DEFAULT_FUZZY_THRESHOLD;
    }
}

package com.tencent.supersonic.common.jsqlparser;

import com.tencent.supersonic.common.config.SqlReplaceConfig;
import com.tencent.supersonic.common.util.ContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 双阈值配置测试：
 * 验证 SqlReplaceHelper 的 columnThreshold()/fuzzyThreshold() 分别取自 SqlReplaceConfig，
 * 且各自驱动对应替换路径；无 Spring 上下文时回退默认值。
 */
class SqlReplaceConfigTest {

    private MockedStatic<ContextUtils> contextUtilsMock;

    @AfterEach
    void tearDown() {
        if (contextUtilsMock != null) {
            contextUtilsMock.close();
            contextUtilsMock = null;
        }
    }

    private void mockConfig(double columnThreshold, double fuzzyThreshold) {
        if (contextUtilsMock != null) {
            contextUtilsMock.close();
        }
        SqlReplaceConfig config = new SqlReplaceConfig();
        config.setColumnThreshold(columnThreshold);
        config.setFuzzyThreshold(fuzzyThreshold);
        contextUtilsMock = mockStatic(ContextUtils.class);
        contextUtilsMock.when(() -> ContextUtils.getBean(SqlReplaceConfig.class)).thenReturn(config);
    }

    @Test
    void testDefaultThresholdsWithoutSpringContext() {
        // 无 Spring 上下文时 ContextUtils.getBean 抛异常，应回退默认值
        assertEquals(0.8, SqlReplaceHelper.columnThreshold());
        assertEquals(0.5, SqlReplaceHelper.fuzzyThreshold());
    }

    @Test
    void testConfiguredThresholdsFromBean() {
        mockConfig(0.9, 0.4);
        assertEquals(0.9, SqlReplaceHelper.columnThreshold());
        assertEquals(0.4, SqlReplaceHelper.fuzzyThreshold());
    }

    @Test
    void testFuzzyThresholdDrivesWhereReplace() {
        // 周杰 -> 周杰伦 相似度约为 0.667
        Map<String, String> valueMap = new HashMap<>();
        valueMap.put("周杰伦", "周杰伦");

        // 默认 fuzzyThreshold=0.5：0.667 > 0.5，替换
        assertEquals("周杰伦",
                SqlReplaceHelper.getFuzzyReplaceValue("周杰", valueMap, false));

        // 收紧 fuzzyThreshold=0.7：0.667 <= 0.7，不替换
        mockConfig(0.8, 0.7);
        assertEquals("周杰",
                SqlReplaceHelper.getFuzzyReplaceValue("周杰", valueMap, false));

        // 放宽 fuzzyThreshold=0.1：替换
        mockConfig(0.8, 0.1);
        assertEquals("周杰伦",
                SqlReplaceHelper.getFuzzyReplaceValue("周杰", valueMap, false));
    }

    @Test
    void testColumnThresholdRejectsFuzzySynonym() {
        // 列名路径：value 为英文技术名，要求严格匹配
        Map<String, String> fieldMap = new HashMap<>();
        fieldMap.put("部门", "department");

        // 默认 columnThreshold=0.8：'部' 与 'department' 相似度远低于 0.8，不替换
        assertEquals("部", SqlReplaceHelper.getReplaceValue("部", fieldMap, false));

        // 放宽 columnThreshold=0.1：此场景下最相近 key 仍为 '部门'，其 value 'department' 与 '部' 相似度仍低，应保持不替换
        mockConfig(0.1, 0.5);
        assertEquals("部", SqlReplaceHelper.getReplaceValue("部", fieldMap, false));
    }

    @Test
    void testColumnAndFuzzyThresholdIndependentlyConfigured() {
        // 同一份配置：columnThreshold 高、fuzzyThreshold 低
        mockConfig(0.8, 0.1);
        Map<String, String> fieldMap = new HashMap<>();
        fieldMap.put("部门", "department");

        // 列名路径：入参 '部' 非精确命中，走向模糊；value 'department' 相似度约 0.0，
        // 远低于 columnThreshold=0.8，即使 fuzzyThreshold=0.1 很低也不应替换（列路径只看 columnThreshold）
        assertEquals("部", SqlReplaceHelper.getReplaceValue("部", fieldMap, false));

        // 同一配置下，WHERE 模糊路径使用 fuzzyThreshold=0.1：'周杰'->'周杰伦' 相似度 0.667 > 0.1，替换
        Map<String, String> valueMap = new HashMap<>();
        valueMap.put("周杰伦", "周杰伦");
        assertEquals("周杰伦",
                SqlReplaceHelper.getFuzzyReplaceValue("周杰", valueMap, false));
    }
}

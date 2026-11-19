package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.QueryConfig;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 列名候选 unambiguous 守卫单测：
 * 中文前缀缩写只有在唯一映射到一个标准列名时才注册；同前缀多字段时宁可漏纠也不猜测。
 */
class BaseSemanticCorrectorVariantsGuardTest {

    private static class GuardProbe extends BaseSemanticCorrector {
        Map<String, String> fieldNameMap(ChatQueryContext ctx, Long dataSetId) {
            return getFieldNameMap(ctx, dataSetId);
        }

        @Override
        public void doCorrect(ChatQueryContext chatQueryContext,
                SemanticParseInfo semanticParseInfo) {
            // 仅暴露 fieldNameMap，不执行纠正
        }
    }

    private ChatQueryContext contextWithDimensions(String... dimensionNames) {
        Long dataSetId = 1L;
        ChatQueryContext ctx = new ChatQueryContext();
        List<DataSetSchema> dataSetSchemaList = new ArrayList<>();
        DataSetSchema dataSetSchema = new DataSetSchema();
        dataSetSchema.setQueryConfig(new QueryConfig());
        SchemaElement dataSet = new SchemaElement();
        dataSet.setDataSetId(dataSetId);
        dataSetSchema.setDataSet(dataSet);

        Set<SchemaElement> dimensions = new HashSet<>();
        for (String name : dimensionNames) {
            dimensions.add(SchemaElement.builder().name(name).dataSetId(dataSetId).build());
        }
        dataSetSchema.setDimensions(dimensions);

        dataSetSchemaList.add(dataSetSchema);
        ctx.setSemanticSchema(new SemanticSchema(dataSetSchemaList));
        return ctx;
    }

    @Test
    void registersUnambiguousAbbreviation() {
        Map<String, String> map = new GuardProbe().fieldNameMap(contextWithDimensions("用户名"), 1L);
        assertEquals("用户名", map.get("用户"));
    }

    @Test
    void doesNotRegisterAmbiguousAbbreviation() {
        // 用户号 / 用户编 去末字后都得到"用户" -> 信息冲突，守卫不注册，防止猜测
        Map<String, String> map = new GuardProbe()
                .fieldNameMap(contextWithDimensions("用户号", "用户编"), 1L);
        assertFalse(map.containsKey("用户"));
    }

    @Test
    void registersUnambiguousDeeperAbbreviation() {
        Map<String, String> map = new GuardProbe().fieldNameMap(contextWithDimensions("用户编号"), 1L);
        // 去末字得"用户编"，唯一映射；"用户"并非其缩写，不应注册
        assertEquals("用户编号", map.get("用户编"));
        assertFalse(map.containsKey("用户"));
    }

    @Test
    void plainExactNamesAlwaysRegistered() {
        Map<String, String> map = new GuardProbe().fieldNameMap(contextWithDimensions("用户名"), 1L);
        assertEquals("用户名", map.get("用户名"));
    }
}

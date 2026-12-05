package com.tencent.supersonic.chat.server.executor;

import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.plugin.ChatPlugin;
import com.tencent.supersonic.chat.server.service.PluginService;
import com.tencent.supersonic.common.pojo.DimensionConstants;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.TypeEnums;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.DimensionTimeTypeParams;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.response.ItemResp;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentCapabilityContextBuilderTest {

    private final AgentCapabilityContextBuilder builder = new AgentCapabilityContextBuilder();

    @Test
    void emptyDatasetToolDoesNotCallFullSemanticSchema() {
        Agent agent = new Agent();
        agent.setName("空助手");
        agent.setDescription("仅用于测试");
        agent.setToolConfig("{\"tools\":[]}");

        SemanticLayerService semanticLayerService = mock(SemanticLayerService.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(SemanticLayerService.class))
                    .thenReturn(semanticLayerService);

            AgentCapabilityContextBuilder.CapabilityContext ctx =
                    builder.build(agent, User.getDefaultUser(), "你能查什么数据？");

            assertTrue(ctx.getDataScopeSummary().contains("暂未配置可查询的数据集"));
            verify(semanticLayerService, never()).getSemanticSchema(any());
        }
    }

    @Test
    void explicitDatasetsBuildFullMetadataSummaryWithPluginsAndExamples() {
        Agent agent = new Agent();
        agent.setId(1);
        agent.setName("经营分析助手");
        agent.setDescription("支持销售与用户经营分析");
        agent.setExamples(Arrays.asList("上个月各地区销售额", "近7天新增用户趋势"));
        agent.setToolConfig("{\"tools\":["
                + "{\"type\":\"DATASET\",\"dataSetIds\":[10,20]},"
                + "{\"type\":\"PLUGIN\",\"plugins\":[99]}"
                + "]}");

        DataSetSchema salesSchema = buildSchema(10L, "销售主题", "记录订单与营收",
                Arrays.asList(
                        metric(101L, 10L, "销售额", "元", "订单成交总金额", 50L, Arrays.asList("营收", "GMV")),
                        metric(102L, 10L, "订单量", "单", "有效订单数", 20L, null)),
                Arrays.asList(
                        partitionDim(201L, 10L, "数据日期", "yyyy-MM-dd"),
                        dim(202L, 10L, "地区", "销售大区", 30L)));
        DataSetSchema userSchema = buildSchema(20L, "用户主题", "记录活跃与留存",
                Collections.singletonList(metric(103L, 20L, "活跃用户数", "人", "日活", 10L, null)),
                Collections.singletonList(dim(203L, 20L, "渠道", "获客渠道", 10L)));

        ChatPlugin plugin = new ChatPlugin();
        plugin.setId(99L);
        plugin.setName("BI看板跳转");
        plugin.setPattern("打开经营总览看板");

        SemanticLayerService semanticLayerService = mock(SemanticLayerService.class);
        PluginService pluginService = mock(PluginService.class);
        when(semanticLayerService.getSemanticSchema(any()))
                .thenReturn(new SemanticSchema(Arrays.asList(salesSchema, userSchema)));
        when(pluginService.getPluginList()).thenReturn(Collections.singletonList(plugin));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(SemanticLayerService.class))
                    .thenReturn(semanticLayerService);
            beans.when(() -> ContextUtils.getBean(PluginService.class))
                    .thenReturn(pluginService);

            AgentCapabilityContextBuilder.CapabilityContext ctx =
                    builder.build(agent, User.getDefaultUser(), "你能查哪些数据？");

            verify(semanticLayerService, times(1)).getSemanticSchema(
                    new LinkedHashSet<>(Arrays.asList(10L, 20L)));
            assertTrue(ctx.getDataScopeSummary().contains("销售主题（记录订单与营收）"));
            assertTrue(ctx.getDataScopeSummary().contains("数据日期（格式 yyyy-MM-dd）"));
            assertTrue(ctx.getDataScopeSummary().contains("销售额（单位:元，别名:营收/GMV，订单成交总金额）"));
            assertTrue(ctx.getDataScopeSummary().contains("用户主题（记录活跃与留存）"));
            assertTrue(ctx.getPluginsSummary().contains("BI看板跳转：打开经营总览看板"));
            assertTrue(ctx.getExamplesSummary().contains("上个月各地区销售额"));

            String fallback = builder.buildFallbackAnswer(ctx);
            assertTrue(fallback.contains("**经营分析助手**"));
            assertTrue(fallback.contains("可查询数据范围"));
            assertTrue(fallback.contains("你可以这样问"));
        }
    }

    @Test
    void oversizedSchemasExpandFocusedDatasetAndCompactOthers() {
        List<SchemaElement> salesMetrics = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            salesMetrics.add(metric(100L + i, 10L, "销售指标" + i, "元", "销售详细指标说明" + i, (long) (20 - i), null));
        }
        List<SchemaElement> otherMetrics = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            otherMetrics.add(metric(200L + i, 20L, "财务指标" + i, "元", "财务详细指标说明" + i, (long) (20 - i), null));
        }
        DataSetSchema sales = buildSchema(10L, "销售数据集", "销售明细", salesMetrics,
                Collections.singletonList(dim(301L, 10L, "大区", "销售大区", 10L)));
        DataSetSchema finance = buildSchema(20L, "财务数据集", "财务明细", otherMetrics,
                Collections.singletonList(dim(302L, 20L, "科目", "会计科目", 10L)));

        // 人为设置较紧预算触发分层策略：聚焦“销售数据集”完整展开，其余“财务数据集”紧凑折叠
        String formatted = builder.formatSchemasWithBudget(
                Arrays.asList(sales, finance), "销售数据集里有哪些指标？", 550);

        assertTrue(formatted.contains("销售指标15"));
        assertTrue(formatted.contains("财务数据集"));
        assertTrue(formatted.contains("核心指标（共15个）"));
        assertFalse(formatted.contains("财务指标15"));
        assertTrue(formatted.length() <= 550);
    }

    @Test
    void allModelsResolvesAuthorizedDatasetsAndRespectsCap() {
        Agent agent = new Agent();
        agent.setName("全量助手");
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[-1]}]}");

        ItemResp domain = new ItemResp(1L, 0L, "公共域", TypeEnums.DOMAIN);
        List<DataSetSchema> schemas = new ArrayList<>();
        for (long i = 1; i <= 25; i++) {
            domain.getChildren().add(new ItemResp(i, 1L, "主题" + i, TypeEnums.DATASET));
            if (i <= AgentCapabilityContextBuilder.MAX_ALL_MODEL_DATASETS) {
                schemas.add(buildSchema(i, "主题" + i, "描述" + i,
                        Collections.singletonList(metric(1000L + i, i, "指标" + i, null, null, 1L, null)),
                        Collections.emptyList()));
            }
        }

        SemanticLayerService semanticLayerService = mock(SemanticLayerService.class);
        when(semanticLayerService.getDomainDataSetTree(any()))
                .thenReturn(Collections.singletonList(domain));
        when(semanticLayerService.getSemanticSchema(any()))
                .thenAnswer(inv -> {
                    Set<Long> requested = inv.getArgument(0);
                    assertTrue(requested.size() == AgentCapabilityContextBuilder.MAX_ALL_MODEL_DATASETS);
                    return new SemanticSchema(schemas);
                });

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(SemanticLayerService.class))
                    .thenReturn(semanticLayerService);

            String summary = builder.buildDataScopeSummary(agent, User.getDefaultUser(), "能查什么？");
            assertTrue(summary.contains("共 25 个数据集"));
            assertTrue(summary.contains("前 20 个"));
        }
    }

    private DataSetSchema buildSchema(Long id, String name, String desc,
            List<SchemaElement> metrics, List<SchemaElement> dims) {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement ds = SchemaElement.builder()
                .id(id).dataSetId(id).name(name).description(desc)
                .type(SchemaElementType.DATASET).build();
        schema.setDataSet(ds);
        schema.setMetrics(new LinkedHashSet<>(metrics));
        schema.setDimensions(new LinkedHashSet<>(dims));
        return schema;
    }

    private SchemaElement metric(Long id, Long dsId, String name, String unit, String desc,
            Long useCnt, List<String> alias) {
        return SchemaElement.builder()
                .id(id).dataSetId(dsId).name(name).unit(unit).description(desc)
                .useCnt(useCnt).alias(alias).type(SchemaElementType.METRIC).build();
    }

    private SchemaElement dim(Long id, Long dsId, String name, String desc, Long useCnt) {
        return SchemaElement.builder()
                .id(id).dataSetId(dsId).name(name).description(desc)
                .useCnt(useCnt).type(SchemaElementType.DIMENSION).build();
    }

    private SchemaElement partitionDim(Long id, Long dsId, String name, String format) {
        Map<String, Object> ext = new HashMap<>();
        ext.put(DimensionConstants.DIMENSION_TYPE, DimensionType.partition_time);
        DimensionTimeTypeParams params = new DimensionTimeTypeParams();
        params.setTimeGranularity("day");
        SchemaElement element = SchemaElement.builder()
                .id(id).dataSetId(dsId).name(name).extInfo(ext).typeParams(params)
                .type(SchemaElementType.DIMENSION).build();
        ext.put(DimensionConstants.DIMENSION_TIME_FORMAT, format);
        return element;
    }
}

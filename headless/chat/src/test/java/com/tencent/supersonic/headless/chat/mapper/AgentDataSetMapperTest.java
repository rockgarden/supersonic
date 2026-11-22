package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.query.rule.metric.MetricTopNQuery;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AgentDataSetMapperTest {

    @Test
    void explicitVisitCountIsNotRemovedByAnUnmentionedLongerMetric() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(element(1, "访问数据", "visits", SchemaElementType.DATASET));
        schema.setMetrics(new HashSet<>(Arrays.asList(
                element(2, "访问用户数", "uv", SchemaElementType.METRIC),
                element(3, "访问次数", "pv", SchemaElementType.METRIC),
                element(4, "人均访问次数", "pv_avg", SchemaElementType.METRIC))));
        schema.setDimensions(new HashSet<>(Arrays.asList(
                element(5, "部门", "department", SchemaElementType.DIMENSION),
                element(6, "页面", "page", SchemaElementType.DIMENSION))));
        QueryNLReq request = new QueryNLReq();
        request.setQueryText("分别查询过去30天访问次数最高的部门top3、周杰伦播放量");
        request.setDataSetIds(Collections.singleton(1L));
        ChatQueryContext context = new ChatQueryContext(request);
        context.setSemanticSchema(new SemanticSchema(Collections.singletonList(schema)));

        new AgentDataSetMapper().matchExplicitMetricsAndDimensions(
                request.getQueryText(), schema, 1L, context.getMapInfo());
        MapFilter.filter(context);
        List<SchemaElementMatch> matches = context.getMapInfo().getMatchedElements(1L);

        assertEquals(Collections.singletonList("访问次数"), matches.stream()
                .filter(match -> match.getElement().getType() == SchemaElementType.METRIC)
                .map(match -> match.getElement().getName()).collect(Collectors.toList()));
        assertEquals(Collections.singletonList("部门"), matches.stream()
                .filter(match -> match.getElement().getType() == SchemaElementType.DIMENSION)
                .map(match -> match.getElement().getName()).collect(Collectors.toList()));

        MetricTopNQuery topN = new MetricTopNQuery();
        topN.getParseInfo().getElementMatches().addAll(topN.match(matches, context));
        topN.fillParseInfo(context, 1L);
        assertEquals("pv", topN.getParseInfo().getOrders().iterator().next().getColumn());
    }

    @Test
    void matchesAliasesWithoutAddingUnrelatedFields() {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement users = element(2, "访问用户数", "uv", SchemaElementType.METRIC);
        users.setAlias(Collections.singletonList("访问人数"));
        schema.setMetrics(new HashSet<>(Arrays.asList(users,
                element(3, "访问次数", "pv", SchemaElementType.METRIC))));

        QueryNLReq request = new QueryNLReq();
        request.setQueryText("访问人数");
        ChatQueryContext context = new ChatQueryContext(request);
        new AgentDataSetMapper().matchExplicitMetricsAndDimensions(
                request.getQueryText(), schema, 1L, context.getMapInfo());

        List<SchemaElementMatch> matches = context.getMapInfo().getMatchedElements(1L);
        assertEquals(1, matches.size());
        assertEquals("访问用户数", matches.get(0).getElement().getName());
        assertEquals("访问人数", matches.get(0).getDetectWord());
    }

    @Test
    void doesNotMatchAnIdentifierInsideAnUnrelatedEnglishWord() {
        DataSetSchema schema = new DataSetSchema();
        schema.setMetrics(Collections.singleton(
                element(2, "年龄", "age", SchemaElementType.METRIC)));
        QueryNLReq request = new QueryNLReq();
        ChatQueryContext context = new ChatQueryContext(request);
        AgentDataSetMapper mapper = new AgentDataSetMapper();

        mapper.matchExplicitMetricsAndDimensions("average sales", schema, 1L,
                context.getMapInfo());
        assertEquals(0, context.getMapInfo().getMatchedElements(1L).size());
        mapper.matchExplicitMetricsAndDimensions("AGE统计", schema, 1L, context.getMapInfo());
        assertEquals(1, context.getMapInfo().getMatchedElements(1L).size());
    }

    private SchemaElement element(long id, String name, String bizName, SchemaElementType type) {
        return SchemaElement.builder().id(id).dataSetId(1L).name(name).bizName(bizName)
                .type(type).build();
    }
}

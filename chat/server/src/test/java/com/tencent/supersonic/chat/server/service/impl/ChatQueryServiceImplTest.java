package com.tencent.supersonic.chat.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatQueryServiceImplTest {

    private final ChatQueryServiceImpl service = new ChatQueryServiceImpl();

    @Test
    void extractsTheNamedDependencySlotCaseInsensitively() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("other", "ignored");
        row.put("store_id", 42);
        QueryResult result = result(row);

        assertEquals("42", service.extractDependencySlot(result, "STORE_ID"));
    }

    @Test
    void doesNotSubstituteAnUnrelatedColumnWhenTheSlotIsMissing() {
        QueryResult result = result(Collections.singletonMap("other", "value"));

        assertNull(service.extractDependencySlot(result, "store_id"));
    }

    @Test
    void extractsPageDependencySlotFromLocalizedColumnName() {
        QueryResult result = result(Collections.singletonMap("页面", "搜索页"));

        assertEquals("搜索页", service.extractDependencySlot(result, "页面"));
        assertEquals("搜索页", service.extractDependencySlot(result, "page"));
    }

    @Test
    void normalizesSimilarDatasetsWithoutChangingSource() throws Exception {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement dataSet = SchemaElement.builder().id(10L).name("访问")
                .description("访问统计").build();
        SchemaElement metric = SchemaElement.builder().id(20L).name("人数").build();
        SchemaElement dimension = SchemaElement.builder().id(30L).name("页面")
                .dataSetId(99L).dataSetName("其他").type(SchemaElementType.DIMENSION).build();
        schema.setDataSet(dataSet);
        schema.setDatabaseType("internal");
        schema.setMetrics(new LinkedHashSet<>(Arrays.asList(metric, null)));
        schema.setDimensions(new LinkedHashSet<>(Collections.singletonList(dimension)));
        DataSetSchema emptySchema = new DataSetSchema();
        emptySchema.setMetrics(null);
        emptySchema.setDimensions(null);

        List<DataSetSchema> result =
                service.normalizeSimilarDataSets(Arrays.asList(null, schema, emptySchema));
        assertEquals(2, result.size());
        DataSetSchema normalized = result.get(0);
        assertEquals(10L, normalized.getDataSet().getDataSetId());
        assertEquals("访问", normalized.getDataSet().getDataSetName());
        assertEquals(SchemaElementType.DATASET, normalized.getDataSet().getType());
        SchemaElement normalizedMetric = normalized.getMetrics().iterator().next();
        assertEquals(10L, normalizedMetric.getDataSetId());
        assertEquals("访问", normalizedMetric.getDataSetName());
        assertEquals(SchemaElementType.METRIC, normalizedMetric.getType());
        assertEquals(99L, normalized.getDimensions().iterator().next().getDataSetId());
        assertEquals("其他", normalized.getDimensions().iterator().next().getDataSetName());
        assertEquals(SchemaElementType.DIMENSION, normalized.getDimensions().iterator().next().getType());
        assertNull(dataSet.getDataSetId());
        assertNull(metric.getType());

        JsonNode json = new ObjectMapper().valueToTree(result);
        assertEquals("访问统计", json.get(0).get("dataSet").get("description").asText());
        assertEquals("METRIC", json.get(0).get("metrics").get(0).get("type").asText());
        assertTrue(json.get(0).get("databaseType").isNull());
        assertTrue(json.get(1).get("dataSet").isNull());
        assertTrue(json.get(1).get("metrics").isEmpty());
        assertTrue(json.get(1).get("dimensions").isEmpty());
    }

    private QueryResult result(Map<String, Object> row) {
        QueryResult result = new QueryResult();
        result.setQueryResults(Collections.singletonList(row));
        return result;
    }
}

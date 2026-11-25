package com.tencent.supersonic.headless.core.translator.parser;

import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.DimSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.SemanticSchemaResp;
import com.tencent.supersonic.headless.core.pojo.Ontology;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.pojo.SqlQuery;
import com.tencent.supersonic.headless.core.utils.SqlGenerateUtils;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

class SqlQueryParserTest {

    @Test
    void preservesCteOutputAliasWhenTranslatingAndExecuting() throws Exception {
        MetricSchemaResp metric = new MetricSchemaResp();
        metric.setName("停留时长");
        metric.setBizName("stay_hours");
        DimSchemaResp dimension = new DimSchemaResp();
        dimension.setName("用户名");
        dimension.setBizName("user_name");
        Ontology ontology = new Ontology();
        ontology.getMetricMap().put("model", Collections.singletonList(metric));
        ontology.getDimensionMap().put("model", Collections.singletonList(dimension));
        SemanticSchemaResp schema = new SemanticSchemaResp();
        schema.setDatabaseResp(DatabaseResp.builder().type("H2").build());
        SqlQuery sql = new SqlQuery();
        sql.setSql("WITH base_data AS (SELECT SUM(`停留时长`) AS `停留时长` "
                + "FROM `数据集` WHERE `用户名` = 'alice') SELECT `停留时长` FROM base_data");
        QueryStatement query = new QueryStatement();
        query.setDataSetId(1L);
        query.setSqlQuery(sql);
        query.setOntology(ontology);
        query.setSemanticSchema(schema);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(SqlGenerateUtils.class))
                    .thenReturn(mock(SqlGenerateUtils.class));
            new SqlQueryParser().parse(query);
        }

        assertNull(query.getErrMsg());
        assertTrue(sql.getSql().contains("SUM(stay_hours) AS `停留时长`"));
        assertTrue(sql.getSql().contains("SELECT `停留时长` FROM base_data"));
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t_1 (user_name VARCHAR, stay_hours INTEGER)");
            statement.execute("INSERT INTO t_1 VALUES ('alice', 2), ('alice', 3), ('bob', 10)");
            try (ResultSet result = statement.executeQuery(sql.getSql().replace('`', '"'))) {
                assertTrue(result.next());
                assertEquals(5, result.getInt(1));
                assertFalse(result.next());
            }
        }
    }

    @Test
    void parsesQuotedSemanticFieldsAndSameNameAliases() throws Exception {
        MetricSchemaResp metric = new MetricSchemaResp();
        metric.setName("利润");
        metric.setBizName("profit");
        DimSchemaResp dimension = new DimSchemaResp();
        dimension.setName("品牌名称");
        dimension.setBizName("brand_name");
        Ontology ontology = new Ontology();
        ontology.getMetricMap().put("model", Collections.singletonList(metric));
        ontology.getDimensionMap().put("model", Collections.singletonList(dimension));
        SemanticSchemaResp schema = new SemanticSchemaResp();
        schema.setDatabaseResp(DatabaseResp.builder().type("H2").build());

        for (String alias : new String[] {"\"brand_name\"", "\"品牌名称\""}) {
            SqlQuery sql = new SqlQuery();
            sql.setSql("SELECT \"品牌名称\" AS " + alias
                    + ", SUM(\"利润\") AS \"total_profit\" FROM \"企业数据集\" "
                    + "GROUP BY \"品牌名称\" ORDER BY \"total_profit\" DESC LIMIT 3");
            QueryStatement statement = new QueryStatement();
            statement.setDataSetId(2L);
            statement.setSqlQuery(sql);
            statement.setOntology(ontology);
            statement.setSemanticSchema(schema);
            try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
                beans.when(() -> ContextUtils.getBean(SqlGenerateUtils.class))
                        .thenReturn(mock(SqlGenerateUtils.class));
                new SqlQueryParser().parse(statement);
            }
            assertNull(statement.getErrMsg());
            assertNotNull(statement.getOntologyQuery());
            assertTrue(statement.getOntologyQuery().getMetrics().contains(metric));
            assertTrue(statement.getOntologyQuery().getDimensions().contains(dimension));
            assertTrue(sql.getSql().contains("brand_name"));
            assertTrue(sql.getSql().contains("SUM(profit)"));
            assertFalse(sql.getSql().contains("\"品牌名称\""));
        }
    }
}

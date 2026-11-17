package com.tencent.supersonic.headless.server.utils;

import com.tencent.supersonic.common.pojo.DimensionConstants;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.Field;
import com.tencent.supersonic.headless.api.pojo.Identify;
import com.tencent.supersonic.headless.api.pojo.ModelDetail;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.enums.IdentifyType;
import com.tencent.supersonic.headless.api.pojo.response.DataSetSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.DimSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

class DataSetSchemaBuilderTest {

    @Test
    void identifyTypeShouldBeRestoredFromModelDetail() {
        DataSetSchemaResp resp = buildDataSetSchemaResp();
        DataSetSchema dataSetSchema = DataSetSchemaBuilder.build(resp);

        SchemaElement primaryKey = findByBizName(dataSetSchema, "user_id");
        SchemaElement foreignKey = findByBizName(dataSetSchema, "dept_id");
        Assertions.assertEquals(DimensionType.primary_key,
                primaryKey.getExtInfo().get(DimensionConstants.DIMENSION_TYPE));
        Assertions.assertEquals(DimensionType.foreign_key,
                foreignKey.getExtInfo().get(DimensionConstants.DIMENSION_TYPE));
        Assertions.assertEquals("user_id", dataSetSchema.getPrimaryKey().getBizName());
    }

    @Test
    void normalDimensionTypeShouldBePreserved() {
        DataSetSchemaResp resp = buildDataSetSchemaResp();
        DataSetSchema dataSetSchema = DataSetSchemaBuilder.build(resp);

        SchemaElement dimension = findByBizName(dataSetSchema, "page");
        Assertions.assertEquals(DimensionType.categorical,
                dimension.getExtInfo().get(DimensionConstants.DIMENSION_TYPE));
    }

    private SchemaElement findByBizName(DataSetSchema dataSetSchema, String bizName) {
        return dataSetSchema.getDimensions().stream()
                .filter(dimension -> bizName.equals(dimension.getBizName())).findFirst()
                .orElseThrow(() -> new AssertionError("dimension not found: " + bizName));
    }

    private DataSetSchemaResp buildDataSetSchemaResp() {
        DataSetSchemaResp resp = new DataSetSchemaResp();
        resp.setId(1L);
        resp.setName("用户数据集");
        resp.setBizName("user_dataset");

        ModelDetail modelDetail = new ModelDetail();
        modelDetail.setFields(
                List.of(new Field("user_id", "BIGINT"), new Field("dept_id", "BIGINT"),
                        new Field("page", "VARCHAR")));
        modelDetail.setIdentifiers(List.of(
                new Identify("用户ID", IdentifyType.primary.name(), "user_id", 1),
                new Identify("部门ID", IdentifyType.foreign.name(), "dept_id", 1)));
        ModelResp modelResp = new ModelResp();
        modelResp.setId(10L);
        modelResp.setModelDetail(modelDetail);
        resp.setModelResps(List.of(modelResp));

        // 维度表中已不再保存primary_key/foreign_key，统一为枚举类型
        resp.setDimensions(List.of(dimension(100L, "user_id"), dimension(101L, "dept_id"),
                dimension(102L, "page")));
        return resp;
    }

    private DimSchemaResp dimension(Long id, String bizName) {
        DimSchemaResp dimension = new DimSchemaResp();
        dimension.setId(id);
        dimension.setName(bizName);
        dimension.setBizName(bizName);
        dimension.setModelId(10L);
        dimension.setType(DimensionType.categorical);
        return dimension;
    }
}

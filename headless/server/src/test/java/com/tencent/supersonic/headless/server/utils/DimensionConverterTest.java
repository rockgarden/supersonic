package com.tencent.supersonic.headless.server.utils;

import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.request.DimensionReq;
import com.tencent.supersonic.headless.api.pojo.response.DimensionResp;
import com.tencent.supersonic.headless.server.persistence.dataobject.DimensionDO;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 验证维度类型(DimensionType)与模型字段语义类型(IdentifyType)的隔离。
 */
class DimensionConverterTest {

    @Test
    void legacyIdentifyTypesShouldNotBeExposedAsDimensionTypes() {
        assertConvertedType("primary_key");
        assertConvertedType("foreign_key");
        assertConvertedType("primary");
        assertConvertedType("foreign");
    }

    @Test
    void dimensionTypesShouldBePreserved() {
        Assertions.assertEquals(DimensionType.categorical, convert("categorical").getType());
        Assertions.assertEquals(DimensionType.time, convert("time").getType());
        Assertions.assertEquals(DimensionType.partition_time, convert("partition_time").getType());
    }

    @Test
    void legacyIdentifyTypeShouldBeNormalizedWhenWriting() {
        DimensionReq dimensionReq = new DimensionReq();
        dimensionReq.setModelId(1L);
        dimensionReq.setType("primary_key");
        DimensionDO dimensionDO = DimensionConverter.convert2DimensionDO(dimensionReq);
        Assertions.assertEquals(DimensionType.categorical.name(), dimensionDO.getType());
    }

    private void assertConvertedType(String storedType) {
        DimensionResp dimensionResp = convert(storedType);
        Assertions.assertEquals(DimensionType.categorical, dimensionResp.getType(),
                storedType + " should not be exposed as a dimension type");
    }

    private DimensionResp convert(String storedType) {
        DimensionDO dimensionDO = new DimensionDO();
        dimensionDO.setId(1L);
        dimensionDO.setModelId(2L);
        dimensionDO.setType(storedType);
        return DimensionConverter.convert2DimensionResp(dimensionDO);
    }
}

package com.tencent.supersonic.headless.server.utils;

import com.tencent.supersonic.headless.api.pojo.Identify;
import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.enums.IdentifyType;
import com.tencent.supersonic.headless.api.pojo.enums.SemanticType;
import com.tencent.supersonic.headless.api.pojo.request.DimensionReq;
import com.tencent.supersonic.headless.server.persistence.dataobject.ModelDO;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class ModelConverterTest {

    @Test
    void identifyShouldBeConvertedToCategoricalDimension() {
        ModelDO modelDO = new ModelDO();
        modelDO.setId(10L);
        Identify primaryIdentify =
                new Identify("用户ID", IdentifyType.primary.name(), "user_id", 1);

        DimensionReq dimensionReq = ModelConverter.convert(primaryIdentify, modelDO);

        Assertions.assertEquals("user_id", dimensionReq.getBizName());
        Assertions.assertEquals(DimensionType.categorical.name(), dimensionReq.getType());
        Assertions.assertEquals(SemanticType.CATEGORY.name(), dimensionReq.getSemanticType());
        Assertions.assertEquals(10L, dimensionReq.getModelId());
    }

    @Test
    void foreignIdentifyShouldBeConvertedToCategoricalDimension() {
        ModelDO modelDO = new ModelDO();
        modelDO.setId(10L);
        Identify foreignIdentify =
                new Identify("部门ID", IdentifyType.foreign.name(), "dept_id", 1);

        DimensionReq dimensionReq = ModelConverter.convert(foreignIdentify, modelDO);

        Assertions.assertEquals(DimensionType.categorical.name(), dimensionReq.getType());
    }
}

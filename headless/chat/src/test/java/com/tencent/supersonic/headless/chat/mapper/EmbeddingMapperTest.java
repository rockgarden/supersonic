package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.chat.knowledge.EmbeddingResult;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EmbeddingMapperTest {

    @Test
    void resolvesCleanBizNameForValueMatchesWithoutAffectingMetricsOrDimensions() {
        EmbeddingResult valueResult = new EmbeddingResult();
        valueResult.setName("用户名:lucy lucy");
        Map<String, String> valueMetadata = new HashMap<>();
        valueMetadata.put("bizName", "lucy");
        valueMetadata.put("type", "VALUE");
        valueResult.setMetadata(valueMetadata);
        assertEquals("lucy", EmbeddingMapper.resolveMatchWord(SchemaElementType.VALUE, valueResult));

        EmbeddingResult valueWithoutBizName = new EmbeddingResult();
        valueWithoutBizName.setName("lucy");
        valueWithoutBizName.setMetadata(Collections.singletonMap("type", "VALUE"));
        assertEquals("lucy",
                EmbeddingMapper.resolveMatchWord(SchemaElementType.VALUE, valueWithoutBizName));

        EmbeddingResult dimensionResult = new EmbeddingResult();
        dimensionResult.setName("部门");
        dimensionResult.setMetadata(Collections.singletonMap("bizName", "department"));
        assertEquals("部门",
                EmbeddingMapper.resolveMatchWord(SchemaElementType.DIMENSION, dimensionResult));
    }
}

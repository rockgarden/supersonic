package com.tencent.supersonic.headless.api.pojo;

import lombok.Data;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
public class DataSetDetail {

    private List<DataSetModelConfig> dataSetModelConfigs = Collections.emptyList();

    private Map<String, Object> ext = new HashMap<>();

}

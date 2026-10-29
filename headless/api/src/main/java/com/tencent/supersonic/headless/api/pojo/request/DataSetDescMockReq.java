package com.tencent.supersonic.headless.api.pojo.request;

import com.tencent.supersonic.headless.api.pojo.DataSetDetail;
import lombok.Data;

import java.util.List;

@Data
public class DataSetDescMockReq {

    private String name;

    private String bizName;

    private String description;

    private List<String> dimensionNames;

    private List<String> metricNames;

    private DataSetDetail dataSetDetail;

    private String prompt;
}


package com.tencent.supersonic.headless.api.pojo.request;

import com.tencent.supersonic.headless.api.pojo.SchemaItem;
import lombok.Data;

import java.util.List;

@Data
public class ModelDescReq {

    private Long modelId;

    private String name;

    private String bizName;

    private String description;

    private String prompt;

    private List<SchemaItem> dimensions;

    private List<SchemaItem> metrics;
}

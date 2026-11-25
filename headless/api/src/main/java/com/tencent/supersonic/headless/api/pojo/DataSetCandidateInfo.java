package com.tencent.supersonic.headless.api.pojo;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

@Data
public class DataSetCandidateInfo implements Serializable {
    private Long dataSetId;
    private String dataSetName;
    private double score;
    private boolean fallback;
    private DataSetSchema dataSetSchema;
    private List<SchemaElementMatch> elementMatches = new ArrayList<>();
}

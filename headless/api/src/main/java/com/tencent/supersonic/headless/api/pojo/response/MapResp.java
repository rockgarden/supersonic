package com.tencent.supersonic.headless.api.pojo.response;

import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class MapResp {

    private final String queryText;
    private final SchemaMapInfo mapInfo;
    private List<DataSetCandidateInfo> dataSetCandidates = new ArrayList<>();

    public MapResp(String queryText, SchemaMapInfo schemaMapInfo) {
        this.queryText = queryText;
        this.mapInfo = schemaMapInfo;
    }

    public MapResp(String queryText, SchemaMapInfo schemaMapInfo,
            List<DataSetCandidateInfo> dataSetCandidates) {
        this.queryText = queryText;
        this.mapInfo = schemaMapInfo;
        if (dataSetCandidates != null) {
            this.dataSetCandidates = dataSetCandidates;
        }
    }
}

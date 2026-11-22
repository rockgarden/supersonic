package com.tencent.supersonic.headless.api.pojo.response;

import com.google.common.collect.Lists;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class SubQuestionGroup implements Serializable {
    private Integer subQuestionId;
    private String rewrittenQuestion;
    private Long dataSetId;
    private Integer dependsOn;
    private String dependencySlot;
    private GroupStatus status;
    private String errorMsg;
    private List<SemanticParseInfo> candidateParses = Lists.newArrayList();

    public enum GroupStatus {
        PENDING, SUCCEEDED, FAILED
    }
}

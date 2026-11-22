package com.tencent.supersonic.headless.api.pojo;

import com.google.common.collect.Lists;
import lombok.Data;

import java.io.Serializable;
import java.util.Collection;
import java.util.List;

@Data
public class SubQuestion implements Serializable {
    private Integer id;
    private Long dataSetId;
    private String rewrittenQuestion;
    private Integer dependsOn;
    private String dependencySlot;
    private String cannotAnswerReason;
    private List<SubQuestion> pendingSubQuestions = Lists.newArrayList();

    public void setDependsOn(Object value) {
        if (value == null) {
            this.dependsOn = null;
        } else if (value instanceof Number) {
            this.dependsOn = ((Number) value).intValue();
        } else if (value instanceof Collection<?> collection) {
            this.dependsOn = collection.stream()
                    .filter(Number.class::isInstance)
                    .map(Number.class::cast)
                    .map(Number::intValue)
                    .findFirst()
                    .orElse(null);
        } else if (value instanceof String stringValue) {
            try {
                this.dependsOn = Integer.valueOf(stringValue.trim());
            } catch (NumberFormatException ignored) {
                this.dependsOn = null;
            }
        } else {
            this.dependsOn = null;
        }
    }
}

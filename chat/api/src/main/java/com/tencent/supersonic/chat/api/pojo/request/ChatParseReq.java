package com.tencent.supersonic.chat.api.pojo.request;

import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatParseReq {
    private String queryText;
    private Integer chatId;
    private Integer agentId;
    private Long dataSetId;
    private User user;
    private QueryFilters queryFilters;
    @Builder.Default
    private boolean saveAnswer = true;
    private boolean disableLLM;
    private boolean decompositionChild;
    private List<SubQuestion> pendingSubQuestions;
    private Long queryId;
    private SemanticParseInfo selectedParse;
}

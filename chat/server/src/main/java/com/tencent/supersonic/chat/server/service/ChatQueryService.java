package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.api.pojo.request.*;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.ChatPaseAndExecuteResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.request.DimensionValueReq;
import com.tencent.supersonic.headless.api.pojo.response.SearchResult;
import jakarta.servlet.http.HttpServletResponse;

import java.util.List;

public interface ChatQueryService {

    List<SearchResult> search(ChatParseReq chatParseReq);

    List<SearchResult> searchAllAgent(ChatParseReq chatParseReq);

    ChatParseResp parse(ChatParseReq chatParseReq);

    QueryResult execute(ChatExecuteReq chatExecuteReq) throws Exception;

    QueryResult getTextSummary(ChatExecuteReq chatExecuteReq);

    QueryResult parseAndExecute(ChatParseReq chatParseReq);

    QueryResult executeDecomposed(ChatParseReq chatParseReq);

    Object queryData(ChatQueryDataReq chatQueryDataReq, User user) throws Exception;

    Object queryDimensionValue(DimensionValueReq dimensionValueReq, User user) throws Exception;

    List<ChatPaseAndExecuteResp> parseAndExecuteEncapsulation(
            List<ChatPaseAndExecuteReq> chatPaseAndExecuteReqList, User user);

    QueryResult executeNoLimit(Long queryId);
    void exportExcel(Long queryId,QueryResult queryResult, HttpServletResponse response);
}

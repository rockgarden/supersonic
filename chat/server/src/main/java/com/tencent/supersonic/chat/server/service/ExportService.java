package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import jakarta.servlet.http.HttpServletResponse;
public interface ExportService {


    /**
     * 导出查询结果
     */
    void exportQueryResult(QueryResult queryResult, HttpServletResponse response);

}
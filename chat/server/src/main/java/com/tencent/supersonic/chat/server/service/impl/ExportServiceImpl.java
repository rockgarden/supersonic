package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ExportService;
import com.tencent.supersonic.chat.server.util.ExcelExportUtil;
import com.tencent.supersonic.common.pojo.QueryColumn;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ExportServiceImpl implements ExportService {

    private final ExcelExportUtil excelExportUtil;

    /**
     * 导出查询结果
     */
    public void exportQueryResult(QueryResult queryResult, HttpServletResponse response) {
        try {
            // 1. 获取数据
            List<Map<String, Object>> queryResults = queryResult.getQueryResults();
            List<QueryColumn> queryColumns = queryResult.getQueryColumns();

            if (queryResults == null || queryResults.isEmpty()) {
                log.warn("查询结果为空，无数据可导出");
                response.setContentType("text/plain;charset=UTF-8");
                response.getWriter().write("暂无数据可导出");
                return;
            }

            // 2. 生成文件名（包含时间戳）
            String fileName = generateFileName(queryResult);

            // 3. 执行导出
            excelExportUtil.exportToResponse(queryResults, queryColumns, fileName, response);

            log.info("查询结果导出完成，queryId: {}", queryResult.getQueryId());

        } catch (IOException e) {
            log.error("导出失败", e);
            try {
                response.setContentType("text/plain;charset=UTF-8");
                response.getWriter().write("导出失败: " + e.getMessage());
            } catch (IOException ioException) {
                log.error("写入错误信息失败", ioException);
            }
        }
    }

    /**
     * 生成文件名
     */
    private String generateFileName(QueryResult queryResult) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String baseName = "数据导出";

        // 如果有查询ID，可以加入文件名
        if (queryResult.getQueryId() != null) {
            return String.format("查询结果_%d_%s", queryResult.getQueryId(), timestamp);
        }
        return String.format("%s_%s", baseName, timestamp);
    }
}
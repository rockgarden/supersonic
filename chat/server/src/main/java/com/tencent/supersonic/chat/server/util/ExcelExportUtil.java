package com.tencent.supersonic.chat.server.util;

import com.tencent.supersonic.common.pojo.QueryColumn;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Component
public class ExcelExportUtil {

    private static final Logger log = LoggerFactory.getLogger(ExcelExportUtil.class);

    // 默认导出行数上限（保护系统，可根据需要调整）
    private static final int MAX_EXPORT_ROWS = 100000;

    // 内存中保留的行数，超过则写入磁盘
    private static final int ROW_ACCESS_WINDOW_SIZE = 1000;

    /**
     * 导出Excel到HttpServletResponse
     */
    public void exportToResponse(List<Map<String, Object>> queryResults,
                                 List<QueryColumn> queryColumns,
                                 String fileName,
                                 HttpServletResponse response) throws IOException {

        // 参数校验
        if (queryResults == null || queryResults.isEmpty()) {
            log.warn("导出数据为空，取消导出");
            return;
        }

        // 限制最大导出行数，防止OOM
        int exportSize = queryResults.size();
        if (exportSize > MAX_EXPORT_ROWS) {
            log.warn("导出数据量 {} 超过最大限制 {}, 仅导出前 {} 行",
                    exportSize, MAX_EXPORT_ROWS, MAX_EXPORT_ROWS);
            queryResults = queryResults.subList(0, MAX_EXPORT_ROWS);
            exportSize = MAX_EXPORT_ROWS;
        }

        // 设置响应头
        setResponseHeaders(response, fileName);

        // 执行导出
        try (OutputStream outputStream = response.getOutputStream();
             SXSSFWorkbook workbook = new SXSSFWorkbook(ROW_ACCESS_WINDOW_SIZE)) {

            Sheet sheet = workbook.createSheet("数据导出");

            // 1. 创建表头
            createHeaderRow(sheet, queryColumns);

            // 2. 填充数据
            fillDataRows(sheet, queryResults, queryColumns);

            // 3. 自动调整列宽
          //  autoSizeColumns(sheet, queryColumns.size());

            // 4. 写入输出流
            workbook.write(outputStream);
            workbook.dispose();  // 清理临时文件

            log.info("Excel导出成功，共导出 {} 行数据", exportSize);
        } catch (Exception e) {
            log.error("Excel导出失败", e);
            throw new IOException("Excel导出失败: " + e.getMessage(), e);
        }
    }

    /**
     * 设置响应头
     */
    private void setResponseHeaders(HttpServletResponse response, String fileName) throws IOException {
        String encodedFileName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name())
                .replaceAll("\\+", "%20");

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Content-Disposition",
                "attachment;filename*=UTF-8''" + encodedFileName + ".xlsx");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        response.setDateHeader("Expires", 0);
    }

    /**
     * 创建表头行
     */
    private void createHeaderRow(Sheet sheet, List<QueryColumn> queryColumns) {
        Row headerRow = sheet.createRow(0);
        CellStyle headerStyle = createHeaderCellStyle(sheet.getWorkbook());

        for (int i = 0; i < queryColumns.size(); i++) {
            Cell cell = headerRow.createCell(i);
            QueryColumn column = queryColumns.get(i);

            // 使用name作为表头显示名，如果有单位则追加
            String headerName = column.getName();
            if (column.getUnit() != null && !column.getUnit().isEmpty()) {
                headerName += " (" + column.getUnit() + ")";
            }

            cell.setCellValue(headerName);
            cell.setCellStyle(headerStyle);
        }
    }

    /**
     * 创建表头样式
     */
    private CellStyle createHeaderCellStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();

        // 字体
        Font font = workbook.createFont();
        font.setBold(true);
        font.setFontHeightInPoints((short) 11);
        style.setFont(font);

        // 背景色
        style.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);

        // 边框
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);

        // 居中
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);

        return style;
    }

    /**
     * 填充数据行
     */
    private void fillDataRows(Sheet sheet, List<Map<String, Object>> queryResults,
                              List<QueryColumn> queryColumns) {

        // 构建字段名到列位置的映射
        String[] fieldNames = queryColumns.stream()
                .map(QueryColumn::getBizName)
                .toArray(String[]::new);

        CellStyle dataStyle = createDataCellStyle(sheet.getWorkbook());

        for (int rowIndex = 0; rowIndex < queryResults.size(); rowIndex++) {
            Row dataRow = sheet.createRow(rowIndex + 1);
            Map<String, Object> rowData = queryResults.get(rowIndex);

            for (int colIndex = 0; colIndex < fieldNames.length; colIndex++) {
                Cell cell = dataRow.createCell(colIndex);
                String fieldName = fieldNames[colIndex];
                Object value = rowData.get(fieldName);

                // 设置单元格值
                setCellValue(cell, value);
                cell.setCellStyle(dataStyle);
            }
        }
    }

    /**
     * 创建数据单元格样式
     */
    private CellStyle createDataCellStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        return style;
    }

    /**
     * 设置单元格值（自动适配类型）
     */
    private void setCellValue(Cell cell, Object value) {
        if (value == null) {
            cell.setCellValue("");
            return;
        }

        // 根据值类型设置
        if (value instanceof Number) {
            cell.setCellValue(((Number) value).doubleValue());
        } else if (value instanceof Boolean) {
            cell.setCellValue((Boolean) value);
        } else if (value instanceof java.util.Date) {
            cell.setCellValue((java.util.Date) value);
        } else if (value instanceof LocalDateTime) {
            cell.setCellValue(String.valueOf((LocalDateTime) value));
        } else {
            cell.setCellValue(value.toString());
        }
    }

    /**
     * 自动调整列宽
     */
    private void autoSizeColumns(Sheet sheet, int columnCount) {
        for (int i = 0; i < columnCount; i++) {
            sheet.autoSizeColumn(i);
            // 设置最小宽度和最大宽度限制
            int currentWidth = sheet.getColumnWidth(i);
            if (currentWidth < 3000) {
                sheet.setColumnWidth(i, 3000);  // 最小宽度
            } else if (currentWidth > 15000) {
                sheet.setColumnWidth(i, 15000); // 最大宽度
            }
        }
    }
}

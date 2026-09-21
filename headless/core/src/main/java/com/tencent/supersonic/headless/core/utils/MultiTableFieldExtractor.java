package com.tencent.supersonic.headless.core.utils;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.*;
import com.alibaba.druid.sql.ast.statement.*;
import com.alibaba.druid.sql.parser.SQLParserUtils;

import java.util.*;

public class MultiTableFieldExtractor {

    public static Map<String, Set<String>> getFieldsWithSubQuery(String sql) {
        SQLStatement stmt = SQLParserUtils.createSQLStatementParser(sql, "mysql").parseStatement();
        FieldCollector collector = new FieldCollector();
        collector.collect(stmt);
        return collector.getTableFieldsMap();
    }

    static class FieldCollector {

        // 别名 -> 真实表名
        private final Map<String, String> aliasToTable = new LinkedHashMap<>();
        // 真实表名 -> 字段集合
        private final Map<String, Set<String>> tableFieldsMap = new LinkedHashMap<>();

        /**
         * 入口：从 SQLStatement 中提取表名和字段
         */
        public void collect(SQLStatement stmt) {
            if (!(stmt instanceof SQLSelectStatement)) {
                return;
            }
            SQLSelectStatement selectStmt = (SQLSelectStatement) stmt;
            SQLSelect sqlSelect = selectStmt.getSelect();
            if (sqlSelect == null) return;

            // 递归处理，支持 UNION / UNION ALL
            collectSelectQuery(sqlSelect.getQuery());
        }

        /**
         * 递归处理 SELECT 查询，支持 UNION / UNION ALL
         */
        private void collectSelectQuery(SQLSelectQuery query) {
            if (query == null) return;

            // UNION / UNION ALL：递归处理左右分支
            if (query instanceof SQLUnionQuery) {
                SQLUnionQuery unionQuery = (SQLUnionQuery) query;
                collectSelectQuery(unionQuery.getLeft());
                collectSelectQuery(unionQuery.getRight());
                return;
            }

            // 普通 SELECT
            if (!(query instanceof SQLSelectQueryBlock)) {
                return;
            }
            SQLSelectQueryBlock queryBlock = (SQLSelectQueryBlock) query;

            // 1. 先收集 FROM 和 JOIN 中的表名和别名
            collectTableSources(queryBlock.getFrom());

            // 2. 提取 SELECT 列表中的字段
            /*for (SQLSelectItem item : queryBlock.getSelectList()) {
                extractFieldsFromExpr(item.getExpr());
            }*/
            // 2. 提取 SELECT 列表中的字段和别名
            for (SQLSelectItem item : queryBlock.getSelectList()) {
                extractFieldsFromExpr(item.getExpr());
                // 提取计算表达式的别名（如 CONCAT(...) AS yearquarter、1 team_count 等）
                String alias = item.getAlias();
                if (alias != null && !alias.isEmpty()) {
                    for (String tableName : tableFieldsMap.keySet()) {
                        tableFieldsMap.get(tableName).add(alias);
                    }
                }
            }

            // 3. 提取 WHERE 条件中的字段
            if (queryBlock.getWhere() != null) {
                extractFieldsFromExpr(queryBlock.getWhere());
            }

            // 4. 提取 GROUP BY 中的字段
            if (queryBlock.getGroupBy() != null) {
                for (SQLExpr expr : queryBlock.getGroupBy().getItems()) {
                    extractFieldsFromExpr(expr);
                }
            }

            // 5. 提取 ORDER BY 中的字段
            if (queryBlock.getOrderBy() != null) {
                for (SQLSelectOrderByItem item : queryBlock.getOrderBy().getItems()) {
                    extractFieldsFromExpr(item.getExpr());
                }
            }
        }

        /**
         * 递归收集 FROM / JOIN 中的表源，建立别名映射
         */
        private void collectTableSources(SQLTableSource tableSource) {
            if (tableSource == null) return;

            if (tableSource instanceof SQLExprTableSource) {
                SQLExprTableSource exprTable = (SQLExprTableSource) tableSource;
                String tableName = exprTable.getExpr().toString();
                String alias = tableSource.getAlias();
                if (alias != null && !alias.isEmpty()) {
                    aliasToTable.put(alias.toLowerCase(), tableName);
                } else {
                    aliasToTable.put(tableName.toLowerCase(), tableName);
                }
                tableFieldsMap.putIfAbsent(tableName, new LinkedHashSet<>());

            } else if (tableSource instanceof SQLJoinTableSource) {
                SQLJoinTableSource joinTable = (SQLJoinTableSource) tableSource;
                // 递归处理左表和右表
                collectTableSources(joinTable.getLeft());
                collectTableSources(joinTable.getRight());
                // 处理 ON 条件中的字段
                if (joinTable.getCondition() != null) {
                    extractFieldsFromExpr(joinTable.getCondition());
                }
            }
            // 其他类型（如子查询表源）暂不处理
        }

        /**
         * 深度递归提取表达式中所有带表名前缀的字段
         */
        private void extractFieldsFromExpr(SQLExpr expr) {
            if (expr == null) return;

            // 1. 核心：a.storage_location 这种带 owner 的字段
            if (expr instanceof SQLPropertyExpr) {
                SQLPropertyExpr prop = (SQLPropertyExpr) expr;
                String owner = prop.getOwner().toString().toLowerCase();
                String columnName = prop.getName();
                String realTable = aliasToTable.getOrDefault(owner, owner);
                if (tableFieldsMap.containsKey(realTable)) {
                    tableFieldsMap.get(realTable).add(columnName);
                }
                return;
            }

            // 2. 函数调用：CAST(...), EXTRACT(...), DATE_FORMAT(...) 等
            if (expr instanceof SQLMethodInvokeExpr) {
                SQLMethodInvokeExpr method = (SQLMethodInvokeExpr) expr;
                for (SQLExpr arg : method.getArguments()) {
                    extractFieldsFromExpr(arg);
                }
                return;
            }

            // 3. CASE WHEN ... THEN ... END
            if (expr instanceof SQLCaseExpr) {
                SQLCaseExpr caseExpr = (SQLCaseExpr) expr;
                if (caseExpr.getValueExpr() != null) {
                    extractFieldsFromExpr(caseExpr.getValueExpr());
                }
                for (SQLCaseExpr.Item item : caseExpr.getItems()) {
                    if (item.getConditionExpr() != null) {
                        extractFieldsFromExpr(item.getConditionExpr());
                    }
                    if (item.getValueExpr() != null) {
                        extractFieldsFromExpr(item.getValueExpr());
                    }
                }
                if (caseExpr.getElseExpr() != null) {
                    extractFieldsFromExpr(caseExpr.getElseExpr());
                }
                return;
            }

            // 4. 二元表达式：=, >, AND, OR 等
            if (expr instanceof SQLBinaryOpExpr) {
                SQLBinaryOpExpr binary = (SQLBinaryOpExpr) expr;
                extractFieldsFromExpr(binary.getLeft());
                extractFieldsFromExpr(binary.getRight());
                return;
            }

            // 5. CAST 表达式
            if (expr instanceof SQLCastExpr) {
                SQLCastExpr castExpr = (SQLCastExpr) expr;
                if (castExpr.getExpr() != null) {
                    extractFieldsFromExpr(castExpr.getExpr());
                }
                return;
            }

            // 6. BETWEEN ... AND ...
            if (expr instanceof SQLBetweenExpr) {
                SQLBetweenExpr between = (SQLBetweenExpr) expr;
                extractFieldsFromExpr(between.getTestExpr());
                extractFieldsFromExpr(between.getBeginExpr());
                extractFieldsFromExpr(between.getEndExpr());
                return;
            }

            // 7. IN (...)
            if (expr instanceof SQLInListExpr) {
                SQLInListExpr inList = (SQLInListExpr) expr;
                extractFieldsFromExpr(inList.getExpr());
                for (SQLExpr targetExpr : inList.getTargetList()) {
                    extractFieldsFromExpr(targetExpr);
                }
                return;
            }

            // 8. 一元表达式：NOT, - 等
            if (expr instanceof SQLUnaryExpr) {
                extractFieldsFromExpr(((SQLUnaryExpr) expr).getExpr());
                return;
            }

            // 9. 字面量，无需处理
            if (expr instanceof SQLLiteralExpr) {
                return;
            }

            // 10. SELECT * 跳过
            if (expr instanceof SQLAllColumnExpr) {
                return;
            }

            // 11. 裸列名（无表前缀），如 regionname 等
            // 添加到所有已识别的表中，因为这些列可能属于任一已注册的表
            if (expr instanceof SQLIdentifierExpr) {
                SQLIdentifierExpr identifier = (SQLIdentifierExpr) expr;
                String columnName = identifier.getName();
                for (String tableName : tableFieldsMap.keySet()) {
                    tableFieldsMap.get(tableName).add(columnName);
                }
                return;
            }

            // 其他未知类型，可根据需要打印日志排查
            // System.out.println("未处理的表达式类型: " + expr.getClass().getName());
        }

        public Map<String, Set<String>> getTableFieldsMap() {
            return tableFieldsMap;
        }
    }

    // 测试
    public static void main(String[] args) {
        String sql = "SELECT \n" +
                "    a.storage_location,\n" +
                "    b.city,\n" +
                "    b.reserve_location,\n" +
                "    b.reserve_longitude,\n" +
                "    b.reserve_latitude,\n" +
                "    a.resource_name,\n" +
                "    CASE a.material_type \n" +
                "        WHEN 1 THEN '应急抢通' \n" +
                "        WHEN 2 THEN '应急救援' \n" +
                "        WHEN 3 THEN '应急防护' \n" +
                "        WHEN 4 THEN '应急运输' \n" +
                "        WHEN 5 THEN '应急通信' \n" +
                "        WHEN 6 THEN '应急监测' \n" +
                "        ELSE '安全应急' \n" +
                "    END AS material_type,\n" +
                "    CASE a.storage_method \n" +
                "        WHEN 1 THEN '随队伍储备'\n" +
                "        ELSE '集中储备' \n" +
                "    END AS storage_method,\n" +
                "    a.specification_model,\n" +
                "    a.material_count,\n" +
                "    a.leader_name,\n" +
                "    a.contact_info,\n" +
                "    CAST(EXTRACT(YEAR FROM a.report_date) AS CHAR) AS year,\n" +
                "    CASE \n" +
                "        WHEN EXTRACT(MONTH FROM a.report_date) BETWEEN 1 AND 3 THEN '第1季'\n" +
                "        WHEN EXTRACT(MONTH FROM a.report_date) BETWEEN 4 AND 6 THEN '第2季'\n" +
                "        WHEN EXTRACT(MONTH FROM a.report_date) BETWEEN 7 AND 9 THEN '第3季'\n" +
                "        ELSE '第4季'\n" +
                "    END AS yearquarter,\n" +
                "    CAST(a.report_date AS DATE) AS report_date\n" +
                "FROM plugin_emergency_supplies a\n" +
                "INNER JOIN plugin_emergency_reserve_point b \n" +
                "    ON a.storage_location = b.reserve_point_name \n" +
                "    AND CAST(a.report_date AS DATE) = CAST(b.report_date AS DATE)";

        Map<String, Set<String>> result = getFieldsWithSubQuery(sql);
        for (Map.Entry<String, Set<String>> entry : result.entrySet()) {
            System.out.println(entry.getKey() + " -> " + entry.getValue());
        }
    }
}
package com.tencent.supersonic.headless.core.utils;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLOver;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.*;
import com.alibaba.druid.sql.ast.statement.*;
import com.alibaba.druid.sql.parser.SQLParserUtils;

import java.util.*;

public class MultiTableFieldExtractor {

    private static final String AMBIGUOUS_TABLE = "__ambiguous__";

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
        // CTE (WITH 子句) 中的别名 -> 原始 SQL
        private final Map<String, String> cteAliasToSql = new LinkedHashMap<>();
        // 追踪 FROM 主表名，裸列名和别名默认归属该表，避免产生 __ambiguous__
        private String mainTableName;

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

            // 1. 先处理 WITH (CTE) 子句
            if (sqlSelect.getWithSubQuery() != null) {
                for (SQLWithSubqueryClause.Entry entry : sqlSelect.getWithSubQuery().getEntries()) {
                    String cteAlias = entry.getAlias();
                    if (cteAlias != null) {
                        cteAliasToSql.put(cteAlias.toLowerCase(), entry.getSubQuery().toString());
                        aliasToTable.put(cteAlias.toLowerCase(), cteAlias);
                        tableFieldsMap.putIfAbsent(cteAlias, new LinkedHashSet<>());
                    }
                    // 递归提取 CTE 内部查询中的字段
                    if (entry.getSubQuery().getQuery() instanceof SQLSelectQueryBlock) {
                        SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) entry.getSubQuery().getQuery();
                        collectTableSources(subQueryBlock.getFrom());
                        for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                            extractFieldsFromExpr(item.getExpr());
                        }
                    }
                }
            }

            // 2. 递归处理主查询，支持 UNION / UNION ALL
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

            String prevMainTableName = mainTableName;
            mainTableName = null;
            try {
                // 1. 先收集 FROM 和 JOIN 中的表名和别名
                collectTableSources(queryBlock.getFrom());

                // 2. 提取 SELECT 列表中的字段和别名
                for (SQLSelectItem item : queryBlock.getSelectList()) {
                    extractFieldsFromExpr(item.getExpr());
                    // 别名归到主表名下，避免产生 __ambiguous__
                    String alias = item.getAlias();
                    if (alias != null && !alias.isEmpty()) {
                        String targetTable = mainTableName != null ? mainTableName : AMBIGUOUS_TABLE;
                        tableFieldsMap.putIfAbsent(targetTable, new LinkedHashSet<>());
                        tableFieldsMap.get(targetTable).add(alias);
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
                    // 5. 提取 HAVING 中的字段
                    if (queryBlock.getGroupBy().getHaving() != null) {
                        extractFieldsFromExpr(queryBlock.getGroupBy().getHaving());
                    }
                }

                // 6. 提取 ORDER BY 中的字段
                if (queryBlock.getOrderBy() != null) {
                    for (SQLSelectOrderByItem item : queryBlock.getOrderBy().getItems()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                }
            } finally {
                mainTableName = prevMainTableName;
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
                // 第一个物理表即为 FROM 主表，裸列名默认归到它名下
                if (mainTableName == null) {
                    mainTableName = tableName;
                }

            } else if (tableSource instanceof SQLJoinTableSource) {
                SQLJoinTableSource joinTable = (SQLJoinTableSource) tableSource;
                // 递归处理左表和右表
                collectTableSources(joinTable.getLeft());
                collectTableSources(joinTable.getRight());
                // 处理 ON 条件中的字段
                if (joinTable.getCondition() != null) {
                    extractFieldsFromExpr(joinTable.getCondition());
                }
            } else if (tableSource instanceof SQLSubqueryTableSource) {
                // 子查询表源：SELECT * FROM (SELECT ...) t
                SQLSubqueryTableSource subquerySource = (SQLSubqueryTableSource) tableSource;
                SQLSelectQuery subQuery = subquerySource.getSelect().getQuery();
                if (subQuery instanceof SQLSelectQueryBlock) {
                    SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) subQuery;
                    // 递归收集子查询中的表源
                    collectTableSources(subQueryBlock.getFrom());
                    // 提取子查询 SELECT 列中的字段
                    for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                }
                // 注册子查询别名
                String alias = tableSource.getAlias();
                if (alias != null && !alias.isEmpty()) {
                    aliasToTable.put(alias.toLowerCase(), alias);
                    tableFieldsMap.putIfAbsent(alias, new LinkedHashSet<>());
                }
            }
            // 其他类型暂不处理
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

            // 2. 函数/聚合调用：CAST(...), EXTRACT(...), SUM(...), COUNT(...) 等
            // 窗口函数 SUM(...) OVER (PARTITION BY ...) 也在此处理
            if (expr instanceof SQLMethodInvokeExpr) {
                SQLMethodInvokeExpr method = (SQLMethodInvokeExpr) expr;
                for (SQLExpr arg : method.getArguments()) {
                    extractFieldsFromExpr(arg);
                }
                // 处理窗口函数 OVER (PARTITION BY ... ORDER BY ...)
                // getOver() 仅在 SQLAggregateExpr 子类上存在
                if (expr instanceof SQLAggregateExpr) {
                    SQLOver over = ((SQLAggregateExpr) expr).getOver();
                    if (over != null) {
                        if (over.getPartitionBy() != null) {
                            for (SQLExpr partitionExpr : over.getPartitionBy()) {
                                extractFieldsFromExpr(partitionExpr);
                            }
                        }
                        if (over.getOrderBy() != null) {
                            for (SQLSelectOrderByItem orderItem : over.getOrderBy().getItems()) {
                                extractFieldsFromExpr(orderItem.getExpr());
                            }
                        }
                    }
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

            // 10. SELECT * - 标记该表使用了全字段查询
            if (expr instanceof SQLAllColumnExpr) {
                for (String tableName : tableFieldsMap.keySet()) {
                    tableFieldsMap.get(tableName).add("*");
                }
                return;
            }

            // 11. EXISTS / NOT EXISTS 子查询
            if (expr instanceof SQLExistsExpr) {
                SQLExistsExpr existsExpr = (SQLExistsExpr) expr;
                SQLSelect subQuery = existsExpr.getSubQuery();
                if (subQuery != null && subQuery.getQuery() instanceof SQLSelectQueryBlock) {
                    SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) subQuery.getQuery();
                    collectTableSources(subQueryBlock.getFrom());
                    for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                }
                return;
            }

            // 12. 标量子查询：SELECT (SELECT name FROM b WHERE ...) AS n FROM a
            if (expr instanceof SQLQueryExpr) {
                SQLQueryExpr queryExpr = (SQLQueryExpr) expr;
                SQLSelect subQuery = queryExpr.getSubQuery();
                if (subQuery != null && subQuery.getQuery() instanceof SQLSelectQueryBlock) {
                    SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) subQuery.getQuery();
                    collectTableSources(subQueryBlock.getFrom());
                    for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                    if (subQueryBlock.getWhere() != null) {
                        extractFieldsFromExpr(subQueryBlock.getWhere());
                    }
                }
                return;
            }

            // 13. 裸列名（无表前缀），如 regionname 等
            // 归到 FROM 主表名下，未确定主表时用 __ambiguous__ 兜底
            if (expr instanceof SQLIdentifierExpr) {
                SQLIdentifierExpr identifier = (SQLIdentifierExpr) expr;
                String columnName = identifier.getName();
                String targetTable = mainTableName != null ? mainTableName : AMBIGUOUS_TABLE;
                tableFieldsMap.putIfAbsent(targetTable, new LinkedHashSet<>());
                tableFieldsMap.get(targetTable).add(columnName);
                return;
            }

            // 其他未知类型，可根据需要打印日志排查
            // System.out.println("未处理的表达式类型: " + expr.getClass().getName());
        }

        public Map<String, Set<String>> getTableFieldsMap() {
            return tableFieldsMap;
        }
    }

  /*  static class FieldCollector {

        // 别名 -> 真实表名
        private final Map<String, String> aliasToTable = new LinkedHashMap<>();
        // 真实表名 -> 字段集合
        private final Map<String, Set<String>> tableFieldsMap = new LinkedHashMap<>();
        // CTE (WITH 子句) 中的别名 -> 原始 SQL
        private final Map<String, String> cteAliasToSql = new LinkedHashMap<>();

        *//**
         * 入口：从 SQLStatement 中提取表名和字段
         *//*
        public void collect(SQLStatement stmt) {
            if (!(stmt instanceof SQLSelectStatement)) {
                return;
            }
            SQLSelectStatement selectStmt = (SQLSelectStatement) stmt;
            SQLSelect sqlSelect = selectStmt.getSelect();
            if (sqlSelect == null) return;

            // 1. 先处理 WITH (CTE) 子句
            if (sqlSelect.getWithSubQuery() != null) {
                for (SQLWithSubqueryClause.Entry entry : sqlSelect.getWithSubQuery().getEntries()) {
                    String cteAlias = entry.getAlias();
                    if (cteAlias != null) {
                        cteAliasToSql.put(cteAlias.toLowerCase(), entry.getSubQuery().toString());
                        aliasToTable.put(cteAlias.toLowerCase(), cteAlias);
                        tableFieldsMap.putIfAbsent(cteAlias, new LinkedHashSet<>());
                    }
                    // 递归提取 CTE 内部查询中的字段
                    if (entry.getSubQuery().getQuery() instanceof SQLSelectQueryBlock) {
                        SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) entry.getSubQuery().getQuery();
                        collectTableSources(subQueryBlock.getFrom());
                        for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                            extractFieldsFromExpr(item.getExpr());
                        }
                    }
                }
            }

            // 2. 递归处理主查询，支持 UNION / UNION ALL
            collectSelectQuery(sqlSelect.getQuery());
        }

        *//**
         * 递归处理 SELECT 查询，支持 UNION / UNION ALL
         *//*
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

            // 2. 提取 SELECT 列表中的字段和别名
            for (SQLSelectItem item : queryBlock.getSelectList()) {
                extractFieldsFromExpr(item.getExpr());
                // 别名放入 __ambiguous__，不再污染所有已注册表
                String alias = item.getAlias();
                if (alias != null && !alias.isEmpty()) {
                    tableFieldsMap.putIfAbsent(AMBIGUOUS_TABLE, new LinkedHashSet<>());
                    tableFieldsMap.get(AMBIGUOUS_TABLE).add(alias);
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
                // 5. 提取 HAVING 中的字段
                if (queryBlock.getGroupBy().getHaving() != null) {
                    extractFieldsFromExpr(queryBlock.getGroupBy().getHaving());
                }
            }



            // 6. 提取 ORDER BY 中的字段
            if (queryBlock.getOrderBy() != null) {
                for (SQLSelectOrderByItem item : queryBlock.getOrderBy().getItems()) {
                    extractFieldsFromExpr(item.getExpr());
                }
            }
        }

        *//**
         * 递归收集 FROM / JOIN 中的表源，建立别名映射
         *//*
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
            } else if (tableSource instanceof SQLSubqueryTableSource) {
                // 子查询表源：SELECT * FROM (SELECT ...) t
                SQLSubqueryTableSource subquerySource = (SQLSubqueryTableSource) tableSource;
                SQLSelectQuery subQuery = subquerySource.getSelect().getQuery();
                if (subQuery instanceof SQLSelectQueryBlock) {
                    SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) subQuery;
                    // 递归收集子查询中的表源
                    collectTableSources(subQueryBlock.getFrom());
                    // 提取子查询 SELECT 列中的字段
                    for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                }
                // 注册子查询别名
                String alias = tableSource.getAlias();
                if (alias != null && !alias.isEmpty()) {
                    aliasToTable.put(alias.toLowerCase(), alias);
                    tableFieldsMap.putIfAbsent(alias, new LinkedHashSet<>());
                }
            }
            // 其他类型暂不处理
        }

        *//**
         * 深度递归提取表达式中所有带表名前缀的字段
         *//*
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

            // 2. 函数/聚合调用：CAST(...), EXTRACT(...), SUM(...), COUNT(...) 等
            // 窗口函数 SUM(...) OVER (PARTITION BY ...) 也在此处理
            if (expr instanceof SQLMethodInvokeExpr) {
                SQLMethodInvokeExpr method = (SQLMethodInvokeExpr) expr;
                for (SQLExpr arg : method.getArguments()) {
                    extractFieldsFromExpr(arg);
                }
                // 处理窗口函数 OVER (PARTITION BY ... ORDER BY ...)
                // getOver() 仅在 SQLAggregateExpr 子类上存在
                if (expr instanceof SQLAggregateExpr) {
                    SQLOver over = ((SQLAggregateExpr) expr).getOver();
                    if (over != null) {
                        if (over.getPartitionBy() != null) {
                            for (SQLExpr partitionExpr : over.getPartitionBy()) {
                                extractFieldsFromExpr(partitionExpr);
                            }
                        }
                        if (over.getOrderBy() != null) {
                            for (SQLSelectOrderByItem orderItem : over.getOrderBy().getItems()) {
                                extractFieldsFromExpr(orderItem.getExpr());
                            }
                        }
                    }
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

            // 10. SELECT * - 标记该表使用了全字段查询
            if (expr instanceof SQLAllColumnExpr) {
                for (String tableName : tableFieldsMap.keySet()) {
                    tableFieldsMap.get(tableName).add("*");
                }
                return;
            }

            // 11. EXISTS / NOT EXISTS 子查询
            if (expr instanceof SQLExistsExpr) {
                SQLExistsExpr existsExpr = (SQLExistsExpr) expr;
                SQLSelect subQuery = existsExpr.getSubQuery();
                if (subQuery != null && subQuery.getQuery() instanceof SQLSelectQueryBlock) {
                    SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) subQuery.getQuery();
                    collectTableSources(subQueryBlock.getFrom());
                    for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                }
                return;
            }

            // 12. 标量子查询：SELECT (SELECT name FROM b WHERE ...) AS n FROM a
            if (expr instanceof SQLQueryExpr) {
                SQLQueryExpr queryExpr = (SQLQueryExpr) expr;
                SQLSelect subQuery = queryExpr.getSubQuery();
                if (subQuery != null && subQuery.getQuery() instanceof SQLSelectQueryBlock) {
                    SQLSelectQueryBlock subQueryBlock = (SQLSelectQueryBlock) subQuery.getQuery();
                    collectTableSources(subQueryBlock.getFrom());
                    for (SQLSelectItem item : subQueryBlock.getSelectList()) {
                        extractFieldsFromExpr(item.getExpr());
                    }
                    if (subQueryBlock.getWhere() != null) {
                        extractFieldsFromExpr(subQueryBlock.getWhere());
                    }
                }
                return;
            }

            // 13. 裸列名（无表前缀），如 regionname 等
            // 放入 __ambiguous__ 集合中，不再污染所有已注册表
            if (expr instanceof SQLIdentifierExpr) {
                SQLIdentifierExpr identifier = (SQLIdentifierExpr) expr;
                String columnName = identifier.getName();
                tableFieldsMap.putIfAbsent(AMBIGUOUS_TABLE, new LinkedHashSet<>());
                tableFieldsMap.get(AMBIGUOUS_TABLE).add(columnName);
                return;
            }

            // 其他未知类型，可根据需要打印日志排查
            // System.out.println("未处理的表达式类型: " + expr.getClass().getName());
        }

        public Map<String, Set<String>> getTableFieldsMap() {
            return tableFieldsMap;
        }
    }
*/
    // 测试
    public static void main(String[] args) {
        String sql = "select\n" +
                "  a.report_year,\n" +
                "  a.tid,\n" +
                "  a.lane_type,\n" +
                "  a.landform_code,\n" +
                "  a.landform_chn,\n" +
                "  a.technical_level_code,\n" +
                "  left (a.technical_level_chn, 2) as technical_level_chn,\n" +
                "  a.mileage_kilometer,\n" +
                "  a.road_start_pole,\n" +
                "  a.road_end_pole,\n" +
                "  a.subgrade_width,\n" +
                "  a.pavement_width,\n" +
                "  a.surface_layer_type,\n" +
                "  a.cutoff_point_category,\n" +
                "  a.vacation_year,\n" +
                "  b.regioncode,\n" +
                "  b.regionname,\n" +
                "  a.route_code,\n" +
                "  a.route_abbreviation,\n" +
                "  a.reportyear,\n" +
                "  a.reportmonth,\n" +
                "  a.reportDate,\n" +
                "  a.rStatus,\n" +
                "  a.isActive,\n" +
                "  a.timeCreated,\n" +
                "  a.timeUpdated,\n" +
                "  a.healthPercent,\n" +
                "  a.is_delete,\n" +
                "  a.create_by,\n" +
                "  a.update_by,\n" +
                "  a.create_time,\n" +
                "  a.update_time,\n" +
                "  a.baseupload_id,\n" +
                "  a.region_area\n" +
                "from\n" +
                "  v_rep_highway_detail_v2_1 a\n" +
                "  left join region_config b on b.regioncode = left (a.regioncode, 6)\n" +
                "where\n" +
                "  is_delete = 0";

        Map<String, Set<String>> result = getFieldsWithSubQuery(sql);
        for (Map.Entry<String, Set<String>> entry : result.entrySet()) {
            System.out.println(entry.getKey() + " -> " + entry.getValue());
        }
    }
}
package com.tencent.supersonic.headless.server.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.ArrayList;
import java.util.List;

@Service
public class HybridSqlParserService {
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 混合解析入口
     */
    public List<SqlFieldMapping> parseSql(String sql) {
        try {
            // 1. 优先使用 JSqlParser 解析（性能高，无幻觉）
            return parseWithJSqlParser(sql);
        } catch (Exception e) {
            // 2. 捕获解析异常，降级到 AI 解析（容错率高，处理非标 SQL）
           // System.out.println("JSqlParser 解析失败，降级使用 AI 解析。原因: " + e.getMessage());
           // return parseWithAI(sql);
            return  null;
        }
    }

    /**
     * 方案 A: 使用 JSqlParser 解析
     */
    private List<SqlFieldMapping> parseWithJSqlParser(String sql) throws Exception {
        List<SqlFieldMapping> mappings = new ArrayList<>();
        Statement statement = CCJSqlParserUtil.parse(sql);

        if (statement instanceof Select) {
            PlainSelect plainSelect = (PlainSelect) ((Select) statement).getSelectBody();
            for (SelectItem<?> item : plainSelect.getSelectItems()) {
                String alias = item.getAlias() != null ? item.getAlias().getName().replace("`", "") : null;
                // 简单提取字段名（实际复杂场景需递归处理 Expression）
                Expression expression = item.getExpression();
                String pureFieldName = extractPureField(expression);

                if (pureFieldName != null) {
                    mappings.add(new SqlFieldMapping(pureFieldName, alias));
                }
            }
        }
        return mappings;
    }



   private String extractPureField(Expression expression) {
        // 1. 如果直接是普通字段 (如: reportyear)
        if (expression instanceof Column) {
            return ((Column) expression).getColumnName();
        }

        // 2. 如果是聚合函数 (如: sum(waterway_length))
        if (expression instanceof Function) {
            Function function = (Function) expression;
            List<Expression> params = (List<Expression>) function.getParameters().getExpressions();
            // 提取函数内部的第一个参数（通常聚合函数只传一个字段）
            if (params != null && !params.isEmpty()) {
                return extractPureField(params.get(0)); // 递归处理，防止嵌套函数
            }
        }

        // 3. 处理其他情况（如纯数字、字符串常量、通配符 * 等，按需返回）
        return null;
    }

    /**
     * 方案 B: 降级使用 AI 解析
     */
    private List<SqlFieldMapping> parseWithAI(String sql) {
        try {
            // 1. 构造 Prompt
            String prompt = "你是一个 SQL 解析专家。提取以下 SQL 中 SELECT 子句的字段和别名，以 JSON 数组格式输出，不要包含任何解释文字。\nSQL: " + sql;

            // 2. 调用大模型 API (这里用伪代码模拟返回结果)
            String aiResponse = callAiApi(prompt);

            // 3. 清洗 AI 返回的 Markdown 标记
            String jsonStr = aiResponse.replaceAll(".*?(\\[.*]).*", "$1");

            // 4. 反序列化为 Java 对象
            return objectMapper.readValue(jsonStr, new TypeReference<List<SqlFieldMapping>>() {});
        } catch (Exception e) {
            // AI 也失败时，返回空列表或抛出业务异常
            System.err.println("AI 解析也失败了: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 模拟调用大模型 API
     */
    private String callAiApi(String prompt) {
        // TODO: 实际开发中替换为 OkHttp / RestTemplate 调用通义千问/DeepSeek API
        // 这里模拟 AI 返回的结果
        return "[{\"field\":\"waterway_length\",\"alias\":\"_航道总长度_\"},{\"field\":\"reportyear\",\"alias\":\"年份\"}]";
    }
}

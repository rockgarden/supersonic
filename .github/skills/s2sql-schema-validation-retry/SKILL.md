---
name: s2sql-schema-validation-retry
description: 为 SuperSonic 的 LLMSqlParser 增加轻量级 S2SQL 列名合法性校验与带错误反馈的局部重试机制。用于在大模型生成包含非法/译名幻觉列（如将中文“数据日期/访问次数”误译为“data_date/visit_count”）的 S2SQL 后，立即在 LLMSqlParser 内部携报错反馈局部重试 Text2SQL，避免流转至翻译阶段失败并触发 NL2SQLParser 的全量 MapModeEnum.ALL 回退（重复执行 EmbeddingMapper 与 AgentDataSetMapper）；不替代下游 SqlQueryParser 权威校验，不修改 NL2SQLParser 兜底逻辑，不污染 queryText 与 exemplar 缓存。
---

# S2SQL 列名轻量校验与局部反馈重试（实施方案）

## 目标与边界

### 目标行为

在 `LLMSqlParser.tryParse` 生成 S2SQL 之后、写入 `candidateQueries` 之前，增加一层**轻量级 Schema 列名合法性校验 + 带错误反馈的局部重试**：

1. **前置拦截幻觉列名**：使用与下游 `SqlQueryParser` 一致的字段提取和候选名展开口径，检查候选 S2SQL 中的引用列是否全部存在于目标数据集的合法语义字段中；
2. **局部带反馈重试**：当本轮所有候选 S2SQL 均存在未匹配列时，构造精简的纠错反馈（指出具体非法列名及可用标准列名），在**共享同一重试预算（`recallMaxRetries`）**的前提下直接重试 `runText2SQL`，不再触发上游 `NL2SQLParser` 的 `MapModeEnum.ALL` 全量重跑（省去重复的 `EmbeddingMapper` + `AgentDataSetMapper` LLM 调用）；
3. **部分有效即放行**：在 self-consistency 多候选场景下，若部分候选 SQL 列名合法、部分非法，仅剔除非法候选并保留合法候选，直接结束，不额外调用模型；
4. **安全降级（Fail-open）**：元数据缺失、JSqlParser 解析异常或耗尽重试次数后仍无完全合法 SQL 时，回退保留最后一轮候选 SQL 交由下游既有链路（`RuleSqlCorrector` / `SqlQueryParser` / `NL2SQLParser`）处理，保证**零回归**。

### 明确不做

- **不替代 `SqlQueryParser` 的权威校验**：本节点只做前置轻量字段合法性检查，不改写 `SqlQueryParser` / `DefaultSemanticTranslator` 翻译逻辑；
- **不修改 `NL2SQLParser` 的 `MapModeEnum.ALL` 兜底路径**：当局部重试耗尽或存在映射字段漏召回时，原有兜底分支继续生效；
- **不嵌套重试循环**：严格复用 `LLMSqlParser.tryParse` 现有的 `while (currentRetry <= maxRetries)` 单层重试预算，防止出现 `M × N` 级联放大；
- **不污染 `queryText`、`exemplar` 召回与 `llmResp.sideInfo`**：纠错反馈不得拼接到 `llmReq.queryText`（会破坏 `exemplarService.recallExemplars` 与历史记录）或 `llmResp.sideInfo`（会污染 `Text2SQLExemplar`）。

### 成功判据

- 第一轮 LLM 输出幻觉列名（如 `data_date`、`visit_count`）时，在 `LLMSqlParser` 内部命中校验并携反馈重试一次即收敛出合法中文列名 S2SQL，整次请求不再触发 `ChatWorkflowEngine` 的 `get sql info failed` WARN，也不触发 `MapModeEnum.ALL` 重跑；
- 合法 SQL（含 CTE、聚合别名、反引号标识符、`bizName`、别名、`SchemaItem.generateVariants` 合法变体、`SELECT COUNT(1)` 等无列查询）零误判、零额外 LLM 调用；
- 关闭开关或元数据为空时行为与现状完全一致。

---

## 实现前核对

改动前核实以下文件与行号：

1. `headless/chat/.../parser/llm/LLMSqlParser.java`（50–107 行）：`tryParse` 已具备 `while (currentRetry <= maxRetries)` 循环（`maxRetries` 来自 `LLMParserConfig.getRecallMaxRetries()`，默认 `3`），当前仅在 `sqlRespMap` 为空（异常或 `SqlValidHelper.isValidSQL` 失败）时重试，且重试时会将 `temperature` 从 `0` 抬升至 `0.5`。
2. `headless/chat/.../parser/llm/LLMResponseService.java`（29–106 行）：`getDeduplicationSqlResp` 负责去重与语法校验；`addParseInfo` 从 `parseResult.getLlmResp().getSideInfo()` 构造 `Text2SQLExemplar`。
3. `headless/chat/.../query/llm/s2sql/LLMReq.java`（20–69 行）：请求上下文载体，含 `queryText`、`schema`、`priorExts` 等字段。
4. `headless/chat/.../parser/llm/OnePassSCSqlGenStrategy.java`（80–175 行）：`generatePrompt` 渲染模板；`llmResp.setSideInfo(sideInformation)`（144 行）会落入下游 `Text2SQLExemplar`。
5. `headless/core/.../translator/parser/SqlQueryParser.java`（46–99、422–443 行）：权威字段提取与合法候选名展开逻辑（`SqlSelectHelper.getAllSelectFields` + 排除 `pureAliases` + `getCandidateNames` 覆盖 `name`/`bizName`/`alias`/`SchemaItem.generateVariants`）。
6. `headless/chat/.../parser/ParserConfig.java`（13–75 行）：系统参数注册中心，可新增开关参数。
7. `headless/api/.../pojo/DataSetSchema.java`（16–69 行）：包含目标数据集的全量 `metrics`、`dimensions`、`tags`。

---

## 推荐流程

```text
LLMSqlParser.tryParse(queryCtx, dataSetId)
  ├─ 构造 llmReq（原始 queryText / schema / exemplars）
  ├─ while (currentRetry <= maxRetries):
  │    1. llmResp = requestService.runText2SQL(llmReq)
  │    2. sqlRespMap = responseService.getDeduplicationSqlResp(currentRetry, llmResp)
  │    3. 若 sqlRespMap 为空 -> 按既有逻辑重试（必要时 0 -> 0.5 调温）
  │    4. 若开启 Schema 列名校验:
  │         a) 记录 lastFallbackSqlRespMap / lastFallbackParseResult
  │         b) 逐条校验 sqlRespMap 中的 S2SQL：
  │              - 合法 SQL 放入 validSqlRespMap
  │              - 非法 SQL 记录 unmatchedFields
  │         c) 若 validSqlRespMap 非空 -> 采用 validSqlRespMap，立即 break（不重试）
  │         d) 若全部非法且 currentRetry < maxRetries:
  │              - 组装轻量纠错反馈写入 llmReq.setRetryFeedback(...)
  │              - 不修改 llmReq.queryText，不写入 llmResp.sideInfo
  │              - 保持 temperature=0（仅当本轮错误 SQL 与上一轮完全相同时，才允许按需微调 temperature）
  │              - continue 下一轮 runText2SQL
  │         e) 若耗尽重试（currentRetry == maxRetries）:
  │              - 回退采用 lastFallbackSqlRespMap，交由下游处理
  └─ 将最终 sqlRespMap 写入 queryCtx.candidateQueries
```

---

## 实施方案

### A. 校验器设计：`S2SqlSchemaValidator`（`headless/chat` 模块）

在 `com.tencent.supersonic.headless.chat.parser.llm` 下新增无状态校验组件（或工具类）`S2SqlSchemaValidator`，仅依赖 `headless-api` 与 `common`（`SqlSelectHelper`、`SchemaItem`），不引入 `headless-core` 反向依赖。

1. **提取 SQL 引用字段**（与 `SqlQueryParser.java:46-53` 保持同口径）：
   ```java
   List<String> queryFields = SqlSelectHelper.getAllSelectFields(sql);
   Set<String> queryAliases = SqlSelectHelper.getAliasFields(sql).stream()
           .map(SqlSelectHelper::normalizeIdentifier).collect(Collectors.toSet());
   Set<String> pureAliases = new HashSet<>(queryAliases);
   pureAliases.removeAll(queryFields);
   queryFields.removeAll(pureAliases);
   ```
   - `queryFields` 为空（如 `SELECT COUNT(1) FROM ...`）→ 直接判定合法。
   - 若 JSqlParser 解析抛异常 → 记录 `warn` 并 **Fail-open（判定合法）**，避免因方言语法阻断正常流程。

2. **构建目标数据集的合法列名全集**：
   - 从 `queryCtx.getSemanticSchema().getDataSetSchema(dataSetId)` 获取**全量** `metrics`、`dimensions`、`tags`（若 `DataSetSchema` 为空或所有集合均为空，则 **Fail-open** 跳过校验）。
   - 对每个 `SchemaElement`，按与 `SqlQueryParser.getCandidateNames` 一致的规则展开合法集合：
     - `name` 及 `SchemaItem.generateVariants(name)`；
     - `bizName`；
     - `alias` 列表（每项及按 `[,;，；]` 切分后的子项、尾部去标点、以及 `SchemaItem.generateVariants(a)`）。
   - 若 `PARSER_RULE_CORRECTOR_ENABLE` 为 `true`，可额外纳入无歧义的 `SchemaItem.generateAbbreviationVariants(...)`（与 `BaseSemanticCorrector.getFieldNameMapFromDB` 一致），防止拦截可被 `SchemaCorrector` 修正的简称。

3. **输出结构化校验结果**：
   - 返回 `ValidationResult(boolean valid, List<String> unmatchedFields)`；
   - `unmatchedFields` 为 `queryFields` 中不在合法列名集合里的去重有序列表。

### B. 反馈透传机制：`LLMReq` + `OnePassSCSqlGenStrategy`

1. **`LLMReq` 新增可选字段**：
   ```java
   /**
    * 局部重试时附带的轻量纠错反馈（仅用于渲染本次重试 Prompt，不污染 queryText 与 exemplar）。
    */
   private String retryFeedback;
   ```
2. **反馈内容构造（在 `LLMSqlParser` 中）**：
   - 控制精简、信息密度高，包含三个要素：
     1. 上一轮出错的 SQL 摘要（规范化空白后）；
     2. 未匹配的非法列名列表 `unmatchedFields`；
     3. 当前 `llmReq.getSchema()` 中可用的标准列名清单（去重，最多列举前 50 个，超出时提示以 `Schema` 为准），明确要求直接使用原始标准名并用反引号包裹、禁止翻译为英文。
   - 示例：
     ```text
     [Retry Correction Feedback] Your previous SQL used invalid column(s) not found in Schema: [data_date, visit_count]. Previous SQL: <...>. Please regenerate the SQL using ONLY the exact standard column names from Schema (do NOT translate Chinese column names into English; wrap non-ASCII identifiers in backticks). Available standard columns: [`访问次数`, `访问用户数`, `停留时长`, `人均访问次数`, `数据日期`, `用户名`, `部门`, `页面`].
     ```
3. **`OnePassSCSqlGenStrategy.generatePrompt` 注入反馈**：
   - 仅当 `StringUtils.isNotBlank(llmReq.getRetryFeedback())` 时，将反馈块拼到渲染后的 Prompt 尾部（或紧贴 `#Query:` / `# 输出` 之前），**不修改 `llmReq.queryText`**，**不写入 `llmResp.setSideInfo(...)`**。
   - 这样 `promptHelper.getFewShotExemplars(llmReq)` 和下游保存的 `Text2SQLExemplar` 完全不受重试反馈污染。

### C. 重试循环改造：`LLMSqlParser.tryParse`

1. **配置开关**（`ParserConfig.java`）：
   - 新增参数 `PARSER_SCHEMA_VALIDATE_RETRY_ENABLE`：
     - key: `s2.parser.s2sql.schema-validate-retry.enable`
     - 默认值: `"true"`（允许运维在系统参数中随时热关闭）
   - 复用 `LLMParserConfig.recallMaxRetries`（默认 `3`）作为总重试上限，可选增设 `s2.parser.s2sql.schema-validate-max-retries`（默认 `2`，取 `Math.min(recallMaxRetries, maxSchemaRetries)` 控制延迟上界，最多额外触发 1～2 次局部重试）。

2. **循环内分支逻辑**：
   - 每次 `runText2SQL` 返回有效 `sqlRespMap` 后：
     - 若校验开关关闭 → 直接 `break`（完全保持原逻辑）。
     - 若校验开关开启：
       - 记录 `lastFallbackSqlRespMap = sqlRespMap`、`lastFallbackParseResult = currentParseResult`；
       - 过滤出所有 `validationResult.isValid()` 的条目组成 `validSqlRespMap`；
       - 若 `validSqlRespMap` 非空 → 选用 `validSqlRespMap` 与 `currentParseResult`，清空 `llmReq.setRetryFeedback(null)`，`break`；
       - 若全部非法：
         - 记录 `log.warn("currentRetryRound:{}, detected unmatched columns {} in S2SQL: {}", currentRetry, unmatchedFields, failedSql)`；
         - 若 `currentRetry < maxRetries`：设置 `llmReq.setRetryFeedback(...)`，进入下一轮重试；
         - **温度策略**：反馈驱动的重试因为 Prompt 内容已变化，**优先保持原 `temperature`（如 `0`）不抬升**；仅当上一轮无反馈（空输出/语法错）或本轮产出了与上一轮完全相同的非法 SQL 时，才触发 `0 -> 0.5` 调温破局；
         - 若 `currentRetry == maxRetries`：记录 `log.warn("S2SQL schema validation retries exhausted after {} rounds, falling back to last candidate", maxRetries)`，回退使用 `lastFallbackSqlRespMap` 与 `lastFallbackParseResult`。

### D. 可观测性

- `LLMSqlParser` 明确记录：
  - 命中非法列触发局部重试：`currentRetryRound:{}, schema validation failed, unmatchedColumns:{}, sql:{}`；
  - 局部重试后收敛成功：`currentRetryRound:{}, schema validation passed after retry`；
  - 耗尽重试回退：`schema validation retries exhausted, fallback to last round sql`；
- `OnePassSCSqlGenStrategy` 既有 `keyPipelineLog` 会自然记录重试轮次带反馈的完整 `modelReq` 与 `modelResp`，便于复盘分析。

---

## 验证与交付

```bash
mvn -o -pl headless/chat test -Dtest=S2SqlSchemaValidatorTest,LLMSqlParserTest,OnePassSCSqlGenStrategyTest
mvn -o -pl headless/chat,headless/server test-compile
git diff --check
```

至少覆盖以下单元测试场景：

1. **校验器核心用例（`S2SqlSchemaValidatorTest`）**：
   - 命中幻觉英文列（`WITH daily_visits AS (SELECT data_date, SUM(visit_count) AS total_visits FROM 超音数数据集 ...)`）→ 返回 `valid=false`，`unmatchedFields` 精确为 `[data_date, visit_count]`，不含 CTE 别名 `total_visits`；
   - 合法中文列 + 反引号 + 同名别名（`SUM(\`访问次数\`) AS \`访问次数\``）→ `valid=true`；
   - 合法 `bizName`、多别名（逗号/分号分隔）、`SchemaItem.generateVariants` 合法派生名、`tags` 字段 → `valid=true`；
   - 无列查询（`SELECT COUNT(1) FROM 超音数数据集`）→ `valid=true`；
   - 非法/无法解析的方言 SQL 或空 `DataSetSchema` → Fail-open 返回 `valid=true`。
2. **局部重试编排用例（`LLMSqlParserTest`）**：
   - 第 1 轮返回非法列 SQL、第 2 轮根据 `retryFeedback` 返回合法 SQL → 共调用 2 次 `runText2SQL`，最终采纳第 2 轮合法 SQL，`llmReq.queryText` 全程未被修改，且第 2 轮保持 `temperature=0`；
   - Self-consistency 多候选（1 条合法 + 1 条非法）→ 仅调用 1 次 `runText2SQL`，剔除非法候选、保留合法候选，不重试；
   - 连续达到 `maxRetries` 仍全非法 → 停止重试并回退保留最后一轮候选（不返回空列表导致静默丢诊断）；
   - 开关关闭（`s2.parser.s2sql.schema-validate-retry.enable=false`）→ 仅调用 1 次 `runText2SQL`，直接透传，行为与改造前一致。
3. **Prompt 渲染用例（`OnePassSCSqlGenStrategyTest`）**：
   - 设置 `llmReq.retryFeedback` 后，渲染出的 Prompt 包含纠错反馈，但 `llmResp.getSideInfo()` 不包含反馈内容，不污染 `Text2SQLExemplar`。

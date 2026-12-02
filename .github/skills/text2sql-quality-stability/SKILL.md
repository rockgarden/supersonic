---
name: text2sql-quality-stability
description: 优化 SuperSonic Text2SQL（OnePassSCSqlGenStrategy + PromptHelper + LLMSqlParser + OpenAiModelFactory）的语义准确度与结构化输出稳定性：透传数据集 Description 并对多模型同名维度去重，禁止模型将数据集/表名误判为维度 WHERE 过滤值，收紧 SemanticSql 字段说明与结构化 JSON 格式隔离配置（不波及返回 JSON 数组的 UnitCompletionSqlGenStrategy），并在空 SQL / JSON 反序列化失败时记录异常日志并注入精准格式纠错反馈（首次保持 temperature=0，避免无脑升温引发 BEGIN_ARRAY 反复重试）。不改动 EmbeddingMapper VALUE 召回（留作 P1），不改写数据库表结构。
---

# Text2SQL 质量与稳定性优化（P0 执行计划）

## 背景与问题

在多数据集拆解复测中，子问题 `访问过超音数的部门有哪些？`（`dataSetId=1`，H2 Demo 数据来自 `launchers/standalone/src/main/resources/db/data-h2-demo.sql`）暴露出两类既有下游 Text2SQL 缺陷：

1. **结构化输出抖动与反复重试（耗时 ~25s）**：
   - `OnePassSCSqlGenStrategy` 未启用接口级 JSON 格式约束（`s2.parser.format.json-type` 默认为 `""` 且未注册到 `ParserConfig.getSysParameters()`）；
   - 第 1 轮模型在 `thought` 中展开长篇纠结并把 SQL 写进 `thought`，导致反序列化后 `sql=null` 抛 `IllegalStateException`；
   - 第 2 轮 `LLMSqlParser` 未注入格式纠错反馈，反而直接调用 `bumpTemperatureIfZero` 将 `temperature` 抬升至 `0.5`，模型发散输出 JSON 数组导致 Gson 抛 `JsonSyntaxException: Expected BEGIN_OBJECT but was BEGIN_ARRAY`（且因异常发生在 `logModelCall` 之前，`s2-llm.log` 未记录该轮响应）；
   - 第 3 轮才勉强产出合法 JSON 对象。
2. **把数据集/表名误判为维度 `WHERE` 过滤值（必然查出 0 行空结果）**：
   - `PromptHelper.buildSchemaStr` 只传 `Table=[超音数数据集]`，丢弃了数据集的 `Description`（路由阶段已知 `包含超音数访问统计相关的指标和维度等`，Text2SQL 阶段却看不到）；
   - 多模型同名维度未去重（`用户名` 出现 3 次、`数据日期` 出现 2 次），分散注意力；
   - Prompt 缺少“禁止把数据集/表名臆测为维度过滤值”的明确规则，导致模型生成 `WHERE \`页面\` = '超音数'`（而 `data-h2-demo.sql` 中 `s2_stay_time_statis.page` 实际仅有 `p1`~`p5`，必然返回空表）。

---

## 目标与边界

### 目标行为

1. **Schema 语义完整且无重复噪音**：Text2SQL 阶段完整透传数据集 `Description`，并对多模型同名维度（及指标）按名称去重合并最完整元数据；
2. **杜绝“表名/数据集名当维度过滤值”幻觉**：通过默认 Prompt 与存量自定义 Prompt 运行时注入双重加固，明确表名/业务主体名代表整张表，严禁将其臆测为某维度的 `WHERE` 过滤值；
3. **结构化输出稳定、可观测、低延迟**：
   - 收紧 `SemanticSql.thought` / `sql` 字段说明，防止 `thought` 过长吞掉 `sql`；
   - 修正 `OpenAiModelFactory` 对 `json_object` 误设 `strictJsonSchema(true)` 的兼容性缺陷；
   - 新增独立于 `UnitCompletionSqlGenStrategy` 的 S2SQL JSON 格式参数，避免 `json_object` 破坏返回 JSON 数组的单位补全链路；
   - 在空 SQL / JSON 反序列化失败时补齐 `keyPipeline` 异常日志，并在 `LLMSqlParser` 注入针对性格式纠错 `retryFeedback`，首次格式反馈重试保持 `temperature=0`。

### 明确不做

- **暂不改动 `EmbeddingMapper` 的 `VALUE` 向量召回与清洗**（例如 `"过超音"` 命中 `用户名:lucy lucy` 属于独立 P1 项，留待后续单独立项处理）；
- **不改动 `UnitCompletionSqlGenStrategy` 的 JSON 数组返回契约**；
- **不改动数据库表结构与 Demo 初始化数据**；
- **不改动 `S2SqlSchemaValidator` 的既有列名校验语义**（仍仅做轻量列名校验）。

### 成功判据

- 复测多数据集查询 `利润最高的品牌top 3？统计歌手数据集的歌手数量？访问过超音数的部门有哪些？`（`standalone` + `data-h2-demo.sql`）：
  - 子问题 3 **1 轮即产出合法 JSON 与 S2SQL**（不再出现 `sql=null`、`BEGIN_ARRAY` 与 ~25s 重试）；
  - 不再生成 `WHERE \`页面\` = '超音数'`，能够返回非空部门列表（`HR` / `strategy` / `marketing` / `sales`）；
- 开启 `s2.parser.s2sql.format.json-type=json_object` 时，Text2SQL 使用 `response_format=json_object`（且 `strictJsonSchema=false`），同时 `UnitCompletionSqlGenStrategy` 继续正常返回 JSON 数组，不受影响；
- 全部新增与既有 `common`、`headless/chat` 单元测试 100% 通过。

---

## 实现前核对

改动前核实以下文件与位置：

1. `headless/chat/.../query/llm/s2sql/LLMReq.java`：`LLMSchema` 字段列表（43–53 行）。
2. `headless/chat/.../parser/llm/LLMRequestService.java`：`getLlmReq` 构建 `LLMSchema`（38–81 行），确认 `queryCtx.getSemanticSchema().getDataSet(dataSetId)` 可获取数据集 `SchemaElement` 及其 `description`。
3. `headless/chat/.../parser/llm/PromptHelper.java`：`buildSchemaStr`（189–281 行），核对 `Table=[%s]`、`Metrics=[%s]`、`Dimensions=[%s]` 渲染格式与所有调用方。
4. `headless/chat/.../parser/llm/OnePassSCSqlGenStrategy.java`：
   - `INSTRUCTION`（45–59 行）；
   - `SemanticSql` 字段注解（66–73 行）；
   - `generate` 中 `chatModelConfig` 配置与 `logModelCall` 调用位置（88–122 行）；
   - `generatePrompt` 中自定义 Prompt 运行时注入逻辑（152–179 行）。
5. `headless/chat/.../parser/llm/LLMSqlParser.java`：`tryParse` 重试循环与 `catch (Exception e)` / `bumpTemperatureIfZero`（78–194 行）。
6. `headless/chat/.../parser/ParserConfig.java`：`PARSER_FORMAT_JSON_TYPE`（60–62 行）及 `getSysParameters()`（84–91 行）。
7. `headless/chat/.../parser/llm/UnitCompletionSqlGenStrategy.java`（107–111 行）：确认其共用 `PARSER_FORMAT_JSON_TYPE` 且解析 JSON 数组，**严禁将全局 `PARSER_FORMAT_JSON_TYPE` 默认值改为 `json_object`**。
8. `common/.../langchain4j/provider/OpenAiModelFactory.java`（35–38 行）：核对 `strictJsonSchema(true)` 与 `responseFormat(...)` 组合。

---

## 推荐流程

```text
LLMSqlParser.tryParse (maxRetries=3)
  ├─ 1. LLMRequestService.getLlmReq:
  │     └─ LLMSchema 填充 dataSetName + dataSetDescription + metrics + dimensions
  ├─ 2. PromptHelper.buildSchemaStr:
  │     ├─ Table=[超音数数据集 COMMENT '包含超音数访问统计相关的指标和维度等']
  │     └─ Metrics / Dimensions 按名称去重，合并最完整 alias / DATATYPE / FORMAT / COMMENT
  ├─ 3. OnePassSCSqlGenStrategy.generate:
  │     ├─ 拷贝 ChatModelConfig（不原地修改共享对象）
  │     ├─ 优先读取 s2.parser.s2sql.format.json-type（为空回退 s2.parser.format.json-type）
  │     │    └─ OpenAiModelFactory 仅在 json_schema 时设 strictJsonSchema(true)
  │     ├─ Prompt 包含“表名/数据集名不得作为维度 WHERE 过滤值”约束（默认 + 存量注入幂等）
  │     ├─ SemanticSql: thought 简短且禁写 SQL；sql 必填
  │     └─ 无论成功或异常均写入 KeyPipelineLogUtils 日志
  └─ 4. 失败重试分流 (LLMSqlParser):
        ├─ 列名校验失败 (S2SqlSchemaValidator) -> 原有列名纠错 retryFeedback（首次保持 temp=0）
        ├─ 空 SQL / JSON 解析失败 -> 注入格式纠错 retryFeedback（单 JSON 对象、短 thought、禁数组）
        │    ├─ 第 1 次格式失败：保持 temperature=0（避免发散输出 BEGIN_ARRAY）
        │    └─ 连续格式失败：再升温重试
        └─ 其他网络/服务端异常 -> 沿用既有重试策略
```

---

## 实施方案

### Phase 1：Schema 语义增强与字段去重（`headless/chat`）

1. **`LLMReq.LLMSchema` 新增 `dataSetDescription`**（`LLMReq.java`）：
   - 在 `LLMSchema` 中新增 `private String dataSetDescription;`。
2. **`LLMRequestService.getLlmReq` 透传数据集描述**（`LLMRequestService.java`）：
   - 从 `queryCtx.getSemanticSchema().getDataSet(dataSetId)` 读取 `description`，非空时写入 `llmSchema.setDataSetDescription(...)`。
3. **`PromptHelper.buildSchemaStr` 渲染表描述并去重字段**（`PromptHelper.java`）：
   - 表名渲染：若 `StringUtils.isNotBlank(llmReq.getSchema().getDataSetDescription())`，输出 `String.format("%s COMMENT '%s'", tableStr, description)`（注意清理描述中可能破坏格式的换行符）；为空时保持原样 `tableStr`；
   - 维度与指标按名称去重（`LinkedHashMap<String, SchemaElement>`）：
     - 同名维度合并 `alias` 并集（去重保序）；
     - `DIMENSION_DATA_TYPE` 优先保留非空且非 `"UNKNOWN"` / `"null"` 的类型（例如保留 `Varchar`）；
     - `timeFormat` 与 `description` 优先保留非空值；
     - 同步对 `Metrics` 按 `name` 去重保序（合并 `alias`、优先保留非空 `dataFormatType` / `description` / `defaultAgg`）。

### Phase 2：收紧 Text2SQL Prompt 规则与 `SemanticSql` 字段约束（`headless/chat`）

1. **修订默认 `INSTRUCTION`**（`OnePassSCSqlGenStrategy.java`）：
   - 保持现有 Rule 1–8 核心措辞（兼容 `OnePassSCSqlGenStrategyTest` 既有断言），新增 Rule 9（或补充至规则列表）：
     > `9.NEVER use the table/dataset name or its shorthand (e.g. product/system name in Table) as a WHERE filter value on a dimension column. Only add dimension WHERE filters when the filter value is explicitly requested in Question and supported by Values or unambiguous literal entities; do NOT guess filter values.`
2. **存量自定义 Prompt 运行时幂等注入**（`OnePassSCSqlGenStrategy.java`）：
   - 沿用 `generatePrompt` 中 `hasNamingRule` 的注入机制，新增 `hasFilterValueRule` 检测（检查是否包含 `WHERE filter value` 或 `严禁将表名或数据集名作为维度过滤值`）；
   - 仅当存量 Prompt 缺失该规则时，按中/英文模板在 `# 输出` / `# 示例` / `# 输入` / `#Exemplars:` / `#Query:` 之前插入对应规则，默认 `INSTRUCTION` 不重复注入。
3. **收紧 `SemanticSql` 字段注解**（`OnePassSCSqlGenStrategy.java`）：
   - `thought`：`@Description("brief 1-2 sentence reasoning (under 80 words); NEVER put the final SQL query here.")`
   - `sql`：`@Description("the single final executable SQL query; MUST be non-empty.")`

### Phase 3：JSON 格式约束隔离 + 格式/空 SQL 局部反馈重试（`common` + `headless/chat`）

1. **修正 `OpenAiModelFactory` 的 `strictJsonSchema` 条件**（`OpenAiModelFactory.java`）：
   - 将：
     ```java
     if (modelConfig.getJsonFormat() != null && modelConfig.getJsonFormat()) {
         openAiChatModelBuilder.strictJsonSchema(true)
                 .responseFormat(modelConfig.getJsonFormatType());
     }
     ```
     改为：
     ```java
     if (Boolean.TRUE.equals(modelConfig.getJsonFormat())) {
         String jsonFormatType = modelConfig.getJsonFormatType();
         if ("json_schema".equalsIgnoreCase(jsonFormatType)) {
             openAiChatModelBuilder.strictJsonSchema(true);
         }
         if (StringUtils.isNotBlank(jsonFormatType)) {
             openAiChatModelBuilder.responseFormat(jsonFormatType);
         }
     }
     ```
2. **隔离 S2SQL JSON 格式配置参数并避免原地修改 `ChatModelConfig`**（`ParserConfig.java` + `OnePassSCSqlGenStrategy.java`）：
   - 在 `ParserConfig` 新增参数：
     - `PARSER_S2SQL_FORMAT_JSON_TYPE`：`s2.parser.s2sql.format.json-type`，默认值 `""`，说明：`S2SQL语义解析专用JSON输出格式（留空不强制；可选 json_object 或 json_schema，不影响单位补全数组输出）`，并加入 `getSysParameters()`。
   - 在 `OnePassSCSqlGenStrategy.generate` 中：
     - 优先读取 `PARSER_S2SQL_FORMAT_JSON_TYPE`，为空时兼容回退读 `PARSER_FORMAT_JSON_TYPE`；
     - 通过 `BeanUtils.copyProperties` 拷贝 `ChatModelConfig` 后再设置 `jsonFormat(true)` 和 `jsonFormatType(...)`，避免修改缓存中的原始配置对象。
3. **补齐异常日志与格式/空 SQL 精准反馈重试**（`OnePassSCSqlGenStrategy.java` + `LLMSqlParser.java`）：
   - 在 `OnePassSCSqlGenStrategy.generate` 的推理调用中捕获异常时，先调用 `KeyPipelineLogUtils.logModelCall(keyPipelineLog, "OnePassSCSqlGenStrategy", llmReq.getQueryText(), prompt.text(), "EXCEPTION: " + e.getClass().getSimpleName() + ": " + e.getMessage())` 再抛出（确保 `s2-llm.log` 完整留痕）；
   - 在 `LLMSqlParser.tryParse` 的 `catch (Exception e)` 中新增辅助方法 `isFormatOrEmptySqlException(Throwable e)`（沿 cause 链检查 `IllegalStateException` 且消息包含 `no valid SQL`，或类名/类型命中 `JsonSyntaxException` / `JsonParseException` / `OutputParsingException`）：
     - 命中时（且 `currentRetry < maxRetries`），写入格式纠错反馈：
       ```text
       [Retry Format Feedback] Your previous response failed JSON parsing or returned an empty `sql` field.
       You MUST return ONLY a single valid JSON object with exactly two fields:
       - "thought": brief 1-2 sentence reasoning (NO SQL inside)
       - "sql": one complete executable SQL query (MUST be non-empty)
       Do NOT return a JSON array, multiple objects, or text outside the JSON object.
       ```
     - 引入 `boolean previousFormatFailed` 标记：**首次格式失败时设 `shouldBumpTemperature = false`（保持 `temperature = 0`）**，仅当连续出现格式失败时才允许升温重试；
     - 成功生成合法 SQL 或退出重试循环时清空 `llmReq.setRetryFeedback(null)`。

---

## 落地顺序（分步执行）

1. **Step 1（Provider 兼容与配置隔离）**：修改 `OpenAiModelFactory.java` 与 `ParserConfig.java`；
2. **Step 2（Schema 描述透传与字段去重）**：修改 `LLMReq.java`、`LLMRequestService.java`、`PromptHelper.java`；
3. **Step 3（Prompt 加固、异常日志与格式反馈重试）**：修改 `OnePassSCSqlGenStrategy.java` 与 `LLMSqlParser.java`；
4. **Step 4（补齐单元测试与回归验证）**：新增 `PromptHelperTest`，扩展 `LLMRequestServiceTest`、`OnePassSCSqlGenStrategyTest`、`LLMSqlParserTest`，并运行 `mvn` 回归；
5. **Step 5（H2 Demo 集成复测）**：重启 `standalone` 复测多数据集三子问题查询，核查 `s2-info.log` 与 `s2-llm.log`。

---

## 验证与交付

### 编译与单元测试命令

```bash
mvn -o -pl common clean install -DskipTests
mvn -o -pl headless/chat clean test -Dtest=PromptHelperTest,LLMRequestServiceTest,OnePassSCSqlGenStrategyTest,LLMSqlParserTest,S2SqlSchemaValidatorTest,AgentDataSetMapperTest
git diff --check
```

### 必测单测清单

1. **`PromptHelperTest`（新增）**：
   - `dataSetDescription` 非空时渲染 `Table=[超音数数据集 COMMENT '包含超音数访问统计相关的指标和维度等']`，为空时保持 `Table=[超音数数据集]`；
   - 多模型同名维度（如 3 个 `用户名` 分别带 `null`、`UNKNOWN`、`Varchar`；2 个 `数据日期`）去重为 1 条，并保留 `Varchar`、`FORMAT 'yyyy-MM-dd'`、合并后的 `alias` 与非空 `description`；
   - 指标同名去重保序。
2. **`LLMRequestServiceTest`**：
   - `getLlmReq` 正确将 `SemanticSchema.getDataSet(dataSetId).getDescription()` 写入 `llmReq.getSchema().getDataSetDescription()`。
3. **`OnePassSCSqlGenStrategyTest`**：
   - 默认 `INSTRUCTION` 包含防“表名当维度过滤值”规则且不被二次注入；
   - 存量旧版英文 Prompt 与自定义中文 Prompt 均自动注入防臆测过滤值规则；
   - 配置 `PARSER_S2SQL_FORMAT_JSON_TYPE=json_object` 时传入拷贝后的 `ChatModelConfig`（`jsonFormat=true`, `jsonFormatType="json_object"`），且原 `chatApp.getChatModelConfig()` 未被原地篡改；
   - `extractor.generateSemanticSql` 抛 `JsonSyntaxException` 时，仍记录 `EXCEPTION:` 到 `KeyPipelineLogUtils`。
4. **`LLMSqlParserTest`**：
   - 第 1 轮抛 `IllegalStateException("SQL generation returned no valid SQL")` 或 `JsonSyntaxException` → 第 2 轮注入 `[Retry Format Feedback]` 且**保持 `temperature=0.0`**；第 2 轮成功后清空 `retryFeedback`；
   - 连续 2 轮格式失败 → 第 3 轮触发升温重试（`temperature=0.5`）。

---

## 后续扩展（P1 备忘）

完成本 P0 Skill 并验证稳定后，可视效果按需立项 P1：
- 排查/收紧 `EmbeddingMatchStrategy` 对 `VALUE` 元素的 3-gram 向量召回阈值与过滤策略，并清洗 `LLMRequestService.getMappedValues` 中 `fieldName:` 冗余前缀，消除 `<用户名='用户名:lucy lucy'>` 类脏值干扰。

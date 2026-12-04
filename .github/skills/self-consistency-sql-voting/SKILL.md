---
name: self-consistency-sql-voting
description: 规范与维护 SuperSonic Text2SQL 的 Self-Consistency 多路并发采样与多数投票机制（ParserConfig + PromptHelper + OnePassSCSqlGenStrategy + ResponseHelper + LLMSqlParser/LLMResponseService）。用于在修改、排查或扩展 s2.parser.self-consistency.number（self-consistency执行个数）及 few-shot 随机抽样、并发推理、多数表决打分链路时，确保保留相同 Prompt 的多次独立采样与重复 SQL 的真实频次计数，避免 Map 去重导致投票失效、参数下限越界或 dynamicExemplars 状态污染；不擅自篡改模型 temperature，不破坏下游 S2SqlSchemaValidator 校验与候选打分契约。
---

# Text2SQL Self-Consistency 多路采样与多数投票

SuperSonic 通过系统参数 `s2.parser.self-consistency.number`（`PARSER_SELF_CONSISTENCY_NUMBER`，默认值 `1`）控制 Text2SQL 对同一查询的并发采样次数，并按多数投票（Self-Consistency）为候选 S2SQL 计算权重、选出最优结果。

---

## 目标与边界

### 目标行为

1. **真实执行 `N` 次采样**：当 `s2.parser.self-consistency.number = N`（`N >= 1`）时，无论各路 `Prompt` 文本是否相同，均按 `N` 路并发调用 Text2SQL 模型；
2. **真实多数投票与确定性排序**：保留全部非空 SQL 输出（含重复项）参与频次统计，按票数占比 `count / validOutputs` 计算 `sqlWeight`，并以 `LinkedHashMap` 按得票数降序输出，保证高票 SQL 稳定胜出且下游 `getDeduplicationSqlResp` 优先保留高票变体；
3. **参数与集合边界安全**：
   - `selfConsistencyNumber` 兜底 `>= 1`，`exemplarRecallNumber` 与 `fewShotNumber` 兜底 `>= 0`（非法数字回落默认值）；
   - `fewShotNumber == 0` 时直接返回 `N` 个空列表，不抛越界异常；
   - `mostSimilar` 在 `Collections.shuffle` 之前通过 `max(similarity)` 确定，每轮随机抽样均稳定包含最高相似度样例；
   - `OnePassSCSqlGenStrategy.generate` 结束后在 `finally` 块恢复 `llmReq.dynamicExemplars`，且对传入 `ConcurrentHashMap` 的 exemplar 列表做空值兜底；
4. **默认值零开销**：默认配置 `s2.parser.self-consistency.number = 1` 时仅执行 1 次 LLM 推理，无额外 Token 与延迟开销。

### 明确不做

- **不静默篡改用户配置的模型 `temperature`**：即使 `N > 1`，也不在 `OnePassSCSqlGenStrategy` 内强行覆盖模型 `temperature`（保持由模型配置或 `LLMSqlParser` 重试策略控制）；
- **不破坏单路空输出容错契约**：多路并发中若部分返回空 SQL、其余返回合法 SQL，仍忽略空结果并对有效输出投票；仅当全部为空时抛出 `IllegalStateException("SQL generation returned no valid SQL")`；
- **不改写下游 `S2SqlSchemaValidator` 与 `LLMResponseService` 打分公式**：继续沿用 `sqlWeight` 驱动 `parseInfo.score = queryText.length() * (1 + weight)`，并在多候选场景下由 `LLMSqlParser` 自动剔除未通过列名校验的非法候选。

### 成功判据

- `s2.parser.self-consistency.number = 5` 且无任何 exemplar 时，真实发起 5 次 LLM 推理；若 4 次返回 `SELECT good`、1 次返回 `SELECT bad`，则 `sqlOutput == "SELECT good"`，权重分别为 `0.8` 与 `0.2`，且 `sqlRespMap` 首位为 `"SELECT good"`；
- `s2.parser.self-consistency.number` 配置为 `0`、负数或非法字符串时，自动兜底执行 `1` 次，不抛异常；
- `fewShotNumber = 2`、候选池 6 条时，连续 20 轮抽样每一轮均包含相似度最高的那条 exemplar；
- `llmReq.getDynamicExemplars()` 在 `generate()` 返回后与调用前完全一致。

---

## 核心文件与实现链路

修改或排查时优先核对以下文件与位置：

1. `headless/chat/src/main/java/com/tencent/supersonic/headless/chat/parser/ParserConfig.java`（50–53、89 行）：
   - 注册系统参数 `PARSER_SELF_CONSISTENCY_NUMBER`（key: `s2.parser.self-consistency.number`，默认 `"1"`，模块 `语义解析配置`）。
2. `headless/chat/src/main/java/com/tencent/supersonic/headless/chat/parser/llm/PromptHelper.java`（85–176 行）：
   - `getFewShotExemplars(LLMReq)`：读取 `exemplarRecallNumber`、`fewShotNumber`、`selfConsistencyNumber`（经 `parseIntConfig` 下限兜底），先召回过滤同数据集 exemplar，再生成 `selfConsistencyNumber` 组随机 few-shot 列表，并在 `shuffle` 前锁定 `mostSimilar`。
3. `headless/chat/src/main/java/com/tencent/supersonic/headless/chat/parser/llm/OnePassSCSqlGenStrategy.java`（83–145 行）：
   - 用 `List<Pair<Prompt, List<Text2SQLExemplar>>> promptTasks` 保存全部待执行任务（禁止换回 `Map<Prompt, ...>`）；
   - `try / finally` 保护 `llmReq.dynamicExemplars` 不被污染，并对 `exemplars == null` 做 `Collections.emptyList()` 兜底；
   - 通过 `CopyOnWriteArrayList<String> outputs` 收集每路 `s2Sql.getSql().trim()`，通过 `ConcurrentHashMap<String, List<Text2SQLExemplar>> output2Exemplars` 记录样例映射（`putIfAbsent`）；
   - 将保留重复项的 `outputs` 传入 `ResponseHelper.selfConsistencyVote(outputs)`。
4. `headless/chat/src/main/java/com/tencent/supersonic/headless/chat/parser/llm/ResponseHelper.java`（35–70 行）：
   - `selfConsistencyVote(List<String>)`：使用 `LinkedHashMap` 统计频次，按票数降序排序写入 `votePercentage` 并返回 `(inputMax, votePercentage)`；
   - `buildSqlRespMap(List<Text2SQLExemplar>, Map<String, Double>)`：使用 `LinkedHashMap` 保持降序顺序构造 `Map<String, LLMSqlResp>`。
5. `headless/chat/src/main/java/com/tencent/supersonic/headless/chat/parser/llm/LLMSqlParser.java`（82–172 行）与 `LLMResponseService.java`（65、86–106 行）：
   - 消费 `llmResp.getSqlRespMap()`：先经 `getDeduplicationSqlResp` 按语义等价去重与语法校验（因为输入已按票数降序，等价 SQL 会优先保留高票者），再经 `S2SqlSchemaValidator` 过滤非法列名候选，最后按 `queryText.length() * (1 + sqlWeight)` 写入 `candidateQueries`。

---

## 执行流程

```text
ParserConfig (s2.parser.self-consistency.number = N, 默认 1)
  │
  ▼
PromptHelper.getFewShotExemplars(llmReq)
  ├─ parseIntConfig: selfConsistencyNumber = max(1, N), fewShotNumber = max(0, K)
  ├─ 召回同数据集且 similarity >= 0.7 的 exemplar
  ├─ 若无 exemplar 或 K == 0 -> 返回 N 个 Collections.emptyList()
  └─ 否则循环 N 次：
       1. 拆分 same (> 0.989) 与 noSame (<= 0.989)
       2. 在 shuffle 前取 mostSimilar = max(noSame by similarity)
       3. Collections.shuffle(noSame) 随机抽样并确保包含 same / mostSimilar
  │
  ▼
OnePassSCSqlGenStrategy.generate(llmReq)
  ├─ try/finally 保护并恢复 llmReq.dynamicExemplars
  ├─ 构造 List<Pair<Prompt, List<Text2SQLExemplar>>> promptTasks（长度恒等于 N，不去重 Prompt）
  ├─ promptTasks.parallelStream() 并发调用 extractor.generateSemanticSql(...)
  │    ├─ 忽略 null / blank SQL
  │    └─ outputs.add(sql.trim())（保留所有重复项）；output2Exemplars.putIfAbsent(sql, safeExemplars)
  ├─ 若 outputs 为空 -> throw IllegalStateException("SQL generation returned no valid SQL")
  ├─ ResponseHelper.selfConsistencyVote(outputs) -> 真实频次统计 + 降序 LinkedHashMap
  └─ ResponseHelper.buildSqlRespMap(usedExemplars, votePercentage) -> 降序 LLMSqlResp Map
  │
  ▼
LLMSqlParser.tryParse -> LLMResponseService
  ├─ getDeduplicationSqlResp：按高票优先顺序去重并校验 SQL 语法
  ├─ S2SqlSchemaValidator：剔除非法列名候选，若剩余合法候选非空则直接采纳不重试
  └─ addParseInfo：score = queryText.length() * (1 + sqlWeight)，高票候选自动排在最前
```

---

## 实现与维护约束

后续维护或扩展该链路时，必须遵守以下设计不变量：

1. **严禁对 `promptTasks` 按 `Prompt` 去重**：LangChain4j 的 `Prompt` 基于 `text` 实现 `equals`/`hashCode`，不可使用 `Map<Prompt, ...>` 或 `Set<Prompt>` 存放采样任务，否则相同 Prompt（如无 exemplar 场景）会被合并为单次调用。
2. **严禁对 `outputs` 在投票前去重**：传给 `ResponseHelper.selfConsistencyVote` 的必须是保留重复元素的 `List<String>`，不可传 `Map.keySet()` 或 `Set<String>`，否则所有候选票数归 `1`、多数表决与下游权重打分都会失效。
3. **保持并发集合空值安全**：`output2Exemplars` 为 `ConcurrentHashMap`，Key 与 Value 均不可为 `null`；写入前须确保 `sql` 非空且 `safeExemplars` 非空（空时用 `Collections.emptyList()`）。
4. **保持 `LinkedHashMap` 降序契约**：`selfConsistencyVote` 与 `buildSqlRespMap` 必须按票数降序维护顺序，确保平票可复现且下游 `getDeduplicationSqlResp` 优先保留高票语义等价 SQL。
5. **保持采样保底与请求状态隔离**：`mostSimilar` 必须在 `Collections.shuffle` 之前按相似度最大值选取；`OnePassSCSqlGenStrategy` 按轮次设置 `llmReq.dynamicExemplars` 时必须在 `try / finally` 中恢复原值，避免污染 `LLMSqlParser` 后续重试轮次。

---

## 调优与运维建议

- **默认推荐保持 `1`**：对于能力较强的大模型（或低延迟/控成本场景），默认 `1` 配合 `S2SqlSchemaValidator` 局部纠错重试已足够稳定。
- **何时调大（建议 `3` 或 `5`）**：
  - 接入中小参数模型、单次 Text2SQL 存在偶发波动（如聚合口径/过滤条件抖动），且允许接受约 `N` 倍 Token 消耗时；
  - 若模型 `temperature = 0` 且系统未配置足够多样的 few-shot exemplar，多次相同 Prompt 采样的结果往往高度一致，收益有限；可直接在 **助理管理 → 选中目标助理 → 问题配置 → SQL 生成与修正 → 语义SQL解析（`S2SQL_PARSER`）→ `Temperature（可选覆盖）`** 单独设为 `0.2`～`0.5`（无需改动全局模型连接，不影响其他步骤），或在 **模型管理（编辑对应模型 → `Temperature`）** 调整模型连接。

---

## 验证与交付

修改相关代码后，至少执行以下命令验证：

```bash
mvn -o -pl headless/chat test -Dtest=OnePassSCSqlGenStrategyTest,PromptHelperTest
mvn -o -pl headless/chat,headless/server,chat/server test -Dspotless.skip=true
git diff --check
```

单元测试覆盖清单：

1. **`OnePassSCSqlGenStrategyTest`**：
   - `executesAllSelfConsistencyRunsEvenWithIdenticalPromptsAndVotesByMajority`：5 个完全相同的空 exemplar 列表 → 真实调用 LLM 5 次，4 票 `SELECT good`（`0.8`）胜过 1 票 `SELECT bad`（`0.2`），`sqlRespMap` 首位为 `"SELECT good"`，且 `request.getDynamicExemplars()` 保持原值；
   - `ignoresEmptySqlWhenAnotherInferenceSucceeds`：部分路返回空 SQL 时忽略空结果，其余有效路正常产出；
   - `failsExplicitlyWhenNoInferenceReturnsSql`：全部路返回空 SQL 时明确抛出 `IllegalStateException("SQL generation returned no valid SQL")`。
2. **`PromptHelperTest`**：
   - `clampsNonPositiveSelfConsistencyNumberToAtLeastOne`：`s2.parser.self-consistency.number = "0"` 时兜底返回 1 组；
   - `handlesZeroFewShotNumberWithoutThrowing`：`fewShotNumber = "0"`、`selfConsistencyNumber = "3"` 时返回 3 个空列表且不抛越界异常；
   - `alwaysIncludesMostSimilarExemplarEvenAfterShuffle`：候选池多条 exemplar 下连续 20 轮抽样，每轮均包含最高相似度 exemplar。

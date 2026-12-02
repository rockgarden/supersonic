---
name: remove-dataset-top1-fallback
description: 彻底去除 SuperSonic AgentDataSetMapper 的强制 top-1 兜底伪造候选机制（Prompt 层与代码层），统一透传“真实无匹配”信号，阻断同链路非 Agent Mapper 污染与 NL2SQLParser 的 MapModeEnum.ALL 变相兜底重试，并将无匹配数据集查询稳定分流至 OUT_OF_SCOPE 拒答通道；同时修复 commit b533a64 在 tryDecompose 中的低分漏判、PARTIAL 短路、intercept 屏蔽与 ChatParseResp 重置丢失状态问题。不替代 INTENT_ANALYSIS 意图分析，不改动非 Agent 模式既有逻辑，不新增 QueryState 枚举值。
---

# 去除强制 top-1 兜底伪造候选（执行计划）

## 目标与边界

### 目标行为

彻底消除数据集路由阶段“无匹配却硬凑一个无关数据集”的伪造行为，让无匹配查询在单数据集/多数据集、是否开启 `QUERY_DECOMPOSE` / `INTENT_ANALYSIS` 等全路径下都能诚实识别并走统一拒答通道：

1. **移除 Prompt 层强制非空要求**：修改 `AgentDataSetMapper` 的数据集匹配 Prompt（`DATASET_MATCH_PROMPT` 与 `DECOMPOSE_DATASET_MATCH_PROMPT`），明确允许在无相关数据集时直接返回 `[]`，禁止凑数或硬选“相对最接近”的无关表；
2. **移除代码层 `allDataSets.get(0)` 硬兜底**：在 `AgentDataSetMapper.matchDataSets` 中取消对“真实无匹配”及“多数据集召回失败”的代码级 top-1 伪造；
3. **显式区分三态并隔离下游污染**：
   - **真实无匹配**（`noMatchingDataSet = true`, `dataSetRecallFailed = false`）：LLM 明确返回 `[]` 或全部非兜底候选最高分 `<= 20.0` → 清空/阻断同链路 `EmbeddingMapper` / `KeywordMapper` 污染，经 `ParseResp` / `MapResp` 透传至 `NL2SQLParser`，**跳过 `MapModeEnum.ALL` 全字段重试**，直接分流至 `OUT_OF_SCOPE` 拒答通道（附 `agentIntro` + `dataScopeIntro`，不进入 `ErrorMsgRewriteProcessor`）；
   - **多数据集召回失败**（`noMatchingDataSet = false`, `dataSetRecallFailed = true`）：LLM 异常/超时/输出非法/候选 ID 全部不可解析 → 不伪造 `allDataSets.get(0)`，保留 `agentSelectedDataSetIds = null`，交由 `EmbeddingMapper` + `KeywordMapper` + `HeuristicDataSetResolver` 自然兜底；仍无命中时诚实返回失败，不伪装成 `OUT_OF_SCOPE`；
   - **单数据集召回失败**（`allDataSets.size() == 1 && !preserve && dataSetRecallFailed`）：允许直通该唯一数据集（不存在错选风险），但**绝不对真实无匹配直通**；
4. **修复 `NL2SQLParser` 既有缺口**：补齐 `tryDecompose` 低分无匹配（`<= 20.0`）与原始空态判断、修复 `PARTIAL` 状态下错误 `return true` 短路、修正 `intercept` 优先级与 `parseAgent` 重建 `ChatParseResp` 清空 `bizStatus` 的问题；
5. **加固 `ErrorMsgRewriteProcessor` 约束**：禁止模型在改写普通解析错误时捏造当前可用范围外的虚构数据集名（如 `"Hangzhou traffic dataset"`）。

### 明确不做

- **不改动非 Agent 模式（`isAgentEnabled = false`）**：沿用既有 `EmbeddingMapper` / `KeywordMapper` / `parseOriginal` 流程；
- **不改动显式指定 `dataSetId` 或 `selectedParse` 的请求**：用户或拆解子请求已明确目标数据集时跳过无匹配拦截；
- **不替代 `INTENT_ANALYSIS` 节点**：非数据查询（闲聊/问候）与多需求拆解覆盖判定仍由 `INTENT_ANALYSIS` 负责；
- **不新增 `QueryState` 枚举值**：继续复用 `QueryState.INVALID` + `IntentDecision.BizStatus.OUT_OF_SCOPE` 响应契约；
- **不重写 `EmbeddingMapper` / `KeywordMapper` 匹配算法**：仅在 `noMatchingDataSet = true` 时短路跳过/清理其对 `mapInfo` 的写入。

### 成功判据

- 提问明显超出 Agent 数据范围的问题（如“杭州有多少辆出租车” / `"How many taxis are in Hangzhou?"`），无论 Agent 绑定 1 个还是多个数据集、是否开启 `QUERY_DECOMPOSE` 或 `INTENT_ANALYSIS`，均返回 `bizStatus = OUT_OF_SCOPE` + `agentIntro` + `dataScopeIntro`，不伪造 `allDataSets.get(0)`，不触发 `MapModeEnum.ALL` 二次重试，不生成错误 SQL，也不触发 `ErrorMsgRewriteProcessor` 英文误导提示；
- 当路由 LLM 超时或输出非法 JSON（`dataSetRecallFailed = true`）时，多数据集场景下不再盲选第 0 个数据集覆盖 `EmbeddingMapper`/`KeywordMapper` 的正确命中，且不会误报 `OUT_OF_SCOPE`；
- `INTENT_ANALYSIS` 判定 `PARTIAL` 后即使 `tryDecompose` 二次召回为空，也不出现空 `selectedParses` 报错；
- 提供热回滚参数开关（默认关闭旧兜底），开启回滚开关后可一键恢复既有行为，零不可逆风险。

---

## 实现前核对

改动前核实以下文件与行号：

1. `headless/chat/.../mapper/AgentDataSetMapper.java`：
   - `DATASET_MATCH_PROMPT`（65–98 行，尤其第 8 条 77–78 行）；
   - `DECOMPOSE_DATASET_MATCH_PROMPT`（100–132 行，尤其第 6 条 113–115 行）；
   - `doMap`（171–380 行）与 `matchDataSets`（384–527 行，代码级 top-1 兜底在 490–525 行）。
2. `headless/chat/.../mapper/BaseMapper.java`（29–49 行）与 `launchers/standalone/src/main/resources/META-INF/spring.factories`（3–10 行）：确认 Mapper 串联顺序 `EmbeddingMapper` → `AgentDataSetMapper` → `KeywordMapper` → `QueryFilterMapper` → `PartitionTimeMapper` → `TermDescMapper` → `AllFieldMapper`。
3. `headless/chat/.../ChatQueryContext.java`（30–55 行）、`headless/api/.../response/ParseResp.java`（12–25 行）、`headless/api/.../response/MapResp.java`：确认 `dataSetRecallFailed` 透传方式，沿用同模式透传 `noMatchingDataSet`。
4. `headless/server/.../utils/ChatWorkflowEngine.java`（46–64 行、126–131 行）与 `headless/server/.../facade/service/impl/S2ChatLayerService.java`（45–53 行）：核对 `MAPPING` 阶段如何判断空 `mapInfo` 并流转至 `FINISHED`。
5. `chat/server/.../parser/NL2SQLParser.java`：
   - `parseAgent`（311–412 行，注意 379 行 `new ChatParseResp` 重置与 388–392 行 `MapModeEnum.ALL` 重试）；
   - `doParse`（414–423 行）；
   - `tryDecompose`（480–578 行，含 commit `b533a64` 的 536–565 行）；
   - `isIntentIntercept`（1104–1118 行）与 `INTENT_NO_MATCH_SCORE_THRESHOLD = 20.0`（93 行）。
6. `chat/server/.../processor/parse/ErrorMsgRewriteProcessor.java`（33–61 行）：核对 Prompt 与 `accept` 守卫。
7. `headless/chat/.../parser/ParserConfig.java`（64–80 行）：系统参数注册列表。

---

## 推荐流程

```text
用户请求（Agent 模式，未显式指定 dataSetId / selectedParse）
  ├─ [若启用 INTENT_ANALYSIS] tryIntentAnalysis -> NON_DATA_QUERY / OUT_OF_SCOPE 短路
  ├─ [若启用 QUERY_DECOMPOSE] tryDecompose -> preserve 映射 (S2ChatLayerService.map)
  │    ├─ mapResp.isNoMatchingDataSet() == true（真实 [] 或全部非兜底候选 <= 20，且 !recallFailed）
  │    │    └─ 启用无匹配拒答且当前非 PARTIAL -> 置 OUT_OF_SCOPE + intro -> return true（不落遗留流）
  │    ├─ mapResp.isDataSetRecallFailed() == true -> 记警告，走普通解析（不误拒）
  │    └─ 正常候选 -> 必要性判定 / 拆解计划
  └─ parseAgent 普通解析
       ├─ 第一次 doParse -> ChatWorkflowEngine.MAPPING:
       │    1. EmbeddingMapper
       │    2. AgentDataSetMapper（无代码级 top-1 兜底）:
       │       - LLM 返回 [] 或最高分 <= 20 且 !recallFailed:
       │           * queryCtx.setNoMatchingDataSet(true)
       │           * 清空 mapInfo（消除 EmbeddingMapper 残留）
       │           * 返回空，不写 agentSelectedDataSetIds
       │       - LLM 异常/输出非法 (recallFailed=true):
       │           * 多数据集：不伪造 top-1，留空交由 Embedding/Keyword + HeuristicDataSetResolver
       │           * 单数据集（非 preserve）：可直通唯一数据集
       │    3. 后续 Mapper（Keyword/QueryFilter/PartitionTime/TermDesc/AllField）:
       │       - 若 queryCtx.isNoMatchingDataSet() == true -> 全部短路跳过
       │    4. ChatWorkflowEngine 检测到 noMatchingDataSet == true:
       │       - parseResp.setNoMatchingDataSet(true)
       │       - state = FAILED -> 直接 FINISHED（跳过 PARSING / SQL 生成）
       ├─ NL2SQLParser.parseAgent 收到 parseResp.isNoMatchingDataSet() == true:
       │    - 跳过 MapModeEnum.ALL 全量重试（彻底阻断 AllFieldMapper 变相兜底）
       │    - 启用无匹配拒答时写入 bizStatus=OUT_OF_SCOPE + agentIntro + dataScopeIntro + errorMsg
       └─ ErrorMsgRewriteProcessor.accept:
            - bizStatus 为 NON_DATA_QUERY / OUT_OF_SCOPE 时直接返回 false（不改写）
```

---

## 实施方案

### Phase 1：语义信号定义与配置开关（`headless/api` + `headless/chat`）

1. **新增回滚与拦截参数**（`ParserConfig.java`）：
   - `AGENT_TOP1_FALLBACK_ENABLE`：`s2.mapper.agent.top1-fallback.enable`，默认值 `"false"`（`true` 时回退旧版代码级 `allDataSets.get(0)` 兜底，用于灰度兜底/紧急回滚）。
   - `NO_MATCH_DATASET_REJECT_ENABLE`：`s2.parser.no-match-dataset.reject.enable`，默认值 `"true"`（Agent 路由确认真实无匹配数据集时直接分流到 `OUT_OF_SCOPE` 拒答，不再强依赖默认关闭的 `INTENT_ANALYSIS_INTERCEPT`；若 Agent 显式在 `INTENT_ANALYSIS` 上配置了 `intercept=false`，仍尊重 per-agent 显式旁路）。
2. **新增 `noMatchingDataSet` 信号字段**：
   - `ChatQueryContext.java`：新增 `@JsonIgnore private boolean noMatchingDataSet;`
   - `MapResp.java`：新增 `private boolean noMatchingDataSet;`
   - `ParseResp.java`：新增 `private boolean noMatchingDataSet;`
   - `ChatParseResp.java`：无需新增对外字段，复写 `bizStatus = OUT_OF_SCOPE` 即可保持前端契约稳定。

### Phase 2：改造 `AgentDataSetMapper`（移除 Prompt 与代码层强制兜底）

1. **修订 Prompt（`AgentDataSetMapper.java`）**：
   - `DATASET_MATCH_PROMPT`（第 8 条）改为：
     > `8. 如果查询包含多个子问题，只要其中任意子问题或核心指标在可用数据集中有明确对应的数据集，就必须返回对应的数据集，不要因其他子问题无匹配而整体返回 []。仅当查询中的全部需求在可用数据集中均无相关数据集，或可用列表为空时，才直接返回 []，不要强行凑数。`
   - `DATASET_MATCH_PROMPT` 评分档位 `0~19` 描述去掉“仅作为非空兜底”，改为“没有明确相关依据，不应作为有效匹配”。
   - `DECOMPOSE_DATASET_MATCH_PROMPT`（第 6 条）同步改为：
     > `6. 最多返回 4 个候选，按 score 从高到低排序。名额不足时优先保留覆盖不同需求的候选，并在 reason 中说明无法覆盖的需求或不确定性。如果没有任何数据集与查询存在明确语义关联，或可用列表为空，必须直接返回 []，不得凑数。`
2. **抽取低分无匹配判定阈值常量与逐项低分过滤**：
   - 在 `AgentDataSetMapper` 定义 `NO_MATCH_SCORE_THRESHOLD = 20.0`（与 `NL2SQLParser.INTENT_NO_MATCH_SCORE_THRESHOLD` 对齐）。
   - 在 `matchDataSets` 完成候选解析后（`!recallFailed`）：
     - 先逐项剔除 `score <= NO_MATCH_SCORE_THRESHOLD` 的非兜底低分噪声候选（防止混合问题把 `score=10/5` 的无关表带入 `QUERY_DECOMPOSE` 拆解阶段）；
     - 若过滤后候选为空（含 LLM 明确返回 `[]` 或全部非兜底候选均 `<= 20.0`），均判定为**真实无匹配**：设置 `context.setNoMatchingDataSet(true)`、`context.setDataSetRecallFailed(false)`，并返回空候选列表；
     - 在 `doMap` 保留有效候选时，同步清理 `mapInfo` 中前置 `EmbeddingMapper` 写入的无关/被剔除数据集残留（`pruneMapInfoToDataSetIds`）。
   - **保护系统异常边界**：`semanticSchema == null` 或 `StringUtils.isBlank(queryText)` 时保持 `noMatchingDataSet = false`，不得误判为无匹配；`allDataSets` 为空时可按无可用数据集处理（`noMatchingDataSet = true`, `recallFailed = false`）。
3. **移除代码层强制 top-1 兜底（490–525 行）**：
   - 当 `context.isNoMatchingDataSet()` 为 `true` 时：
     - **绝不触发任何代码级 top-1 兜底**；
     - 在 `doMap`（184–188 行）清空 `chatQueryContext.getMapInfo().getDataSetElementMatches().clear()`，抹除前置 `EmbeddingMapper` 的低质残留，并保持 `agentSelectedDataSetIds = null`，直接返回。
   - 当 `context.isDataSetRecallFailed()` 为 `true`（LLM 空输出/非法 JSON/全部 ID 无法解析/抛异常）时：
     - 若开启了紧急回滚开关 `AGENT_TOP1_FALLBACK_ENABLE=true` 且 `!preserve`：按原逻辑回退 `allDataSets.get(0)`；
     - 默认（开关为 `false`）：
       - **多数据集（`allDataSets.size() > 1`）**：返回空列表，不设置 `agentSelectedDataSetIds`，交由 `EmbeddingMapper` / `KeywordMapper` + `HeuristicDataSetResolver` 自然回退；
       - **单数据集（`allDataSets.size() == 1`）且 `!preserve`**：直通该唯一数据集（`fallback=true`），避免单数据集 Agent 因路由模型抖动直接失败。

### Phase 3：阻断后续 Mapper 污染与 `ChatWorkflowEngine` 透传（`headless/chat` + `headless/server`）

1. **`BaseMapper.map` 短路守卫**（[BaseMapper.java](file:///Volumes/mini/git/supersonic-en/headless/chat/src/main/java/com/tencent/supersonic/headless/chat/mapper/BaseMapper.java#L29-L33)）：
   - 在 `if (!accept(chatQueryContext))` 之后增加：
     ```java
     if (chatQueryContext.isNoMatchingDataSet()) {
         log.info("skip {} because AgentDataSetMapper confirmed no matching dataset",
                 this.getClass().getSimpleName());
         return;
     }
     ```
   - 这样一旦 `AgentDataSetMapper` 确认真实无匹配，排在其后的 `KeywordMapper`、`QueryFilterMapper`、`PartitionTimeMapper`、`TermDescMapper`、`AllFieldMapper` 全部不会把孤立词（如“杭州”）污染进 `mapInfo`。
2. **`ChatWorkflowEngine.start` 透传**（[ChatWorkflowEngine.java](file:///Volumes/mini/git/supersonic-en/headless/server/src/main/java/com/tencent/supersonic/headless/server/utils/ChatWorkflowEngine.java#L54-L64)）：
   - 在 `MAPPING` 分支检查 `queryCtx.isNoMatchingDataSet()`：
     ```java
     if (queryCtx.isNoMatchingDataSet()) {
         parseResult.setNoMatchingDataSet(true);
         parseResult.setState(ParseResp.ParseState.FAILED);
         parseResult.setErrorMsg("未找到与问题相关的数据集，已超出本助手的数据查询范围。");
         queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
     } else if (queryCtx.getMapInfo().isEmpty()) {
         ...
     }
     ```
3. **`S2ChatLayerService.map` 透传**（[S2ChatLayerService.java](file:///Volumes/mini/git/supersonic-en/headless/server/src/main/java/com/tencent/supersonic/headless/server/facade/service/impl/S2ChatLayerService.java#L46-L53)）：
   - 增加 `mapResp.setNoMatchingDataSet(queryCtx.isNoMatchingDataSet());`。

### Phase 4：完善 `NL2SQLParser` 全路径拒答与修复 commit `b533a64` 遗留缺陷（`chat/server`）

1. **统一“无匹配数据集拒答”判定辅助方法**（`NL2SQLParser.java`）：
   - 新增 `shouldRejectNoMatchingDataset(Agent agent)`：
     - 若 `intentApp != null && intentApp.getIntercept() != null` → 返回 `intentApp.getIntercept()`（尊重 per-agent 显式配置，含显式旁路 `false`）；
     - 否则若 `decomposeApp != null && decomposeApp.getIntercept() != null` → 返回 `decomposeApp.getIntercept()`；
     - 否则读取 `ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE`（默认 `true`）或 `ParserConfig.INTENT_ANALYSIS_INTERCEPT`（二者任一为 `true` 即拦截）。
   - 新增 `applyOutOfScopeRejection(ParseContext parseContext)`：
     - 仅当当前 `bizStatus` 为 `null` / `NONE` / `NEED_CLARIFICATION` 时写入 `OUT_OF_SCOPE`、`agentIntro`、`dataScopeIntro`、`errorMsg`，并清除 `decompositionWarning`；
     - 返回 `boolean` 表示**最终响应是否处于拒答态**（`NON_DATA_QUERY` 或 `OUT_OF_SCOPE`）。
2. **修复 `tryDecompose`（520–572 行）**：
   - 真实无匹配判定改为基于原始结果：
     ```java
     boolean genuinelyNoMatch = !mapResp.isDataSetRecallFailed()
             && (mapResp.isNoMatchingDataSet()
                     || CollectionUtils.isEmpty(mapResp.getDataSetCandidates()));
     ```
     避免把“原始有候选但被 `allowedDataSetIds`/空 schema 过滤变空”误判为 `OUT_OF_SCOPE`；同时自动覆盖“LLM 返回低分候选 `<= 20.0`”场景（已在 `AgentDataSetMapper` 标为 `noMatchingDataSet = true`）。
   - **修复 `PARTIAL` 短路 Bug**：调用 `boolean rejected = applyOutOfScopeRejection(parseContext);` 仅在 `rejected == true` 时 `return true`；若当前为 `PARTIAL` 未被覆盖，则 `return false` 继续走正常解析，绝不返回空 `selectedParses`。
   - **旁路去重与单数据集映射复用**：
     - 当 `tryDecompose` 确认真实无匹配但拒答关闭（旁路）时，设置 `parseContext.setNoMatchingDataSet(true)`，通知 `parseAgent` 直接以 `FAILED` 结束，跳过阶段 1/阶段 2 重复调用 `EmbeddingMapper` + `AgentDataSetMapper`；
     - 当 `tryDecompose` 过滤低分候选后仅剩 1 个有效非兜底数据集（`candidates.size() == 1 && !fallback`）回退 `parseAgent` 时，将已命中的单数据集及 `mapInfo` 元素映射写入 `parseContext.setDecomposeMatchedParse(...)`，`parseAgent` 阶段 1 直接复用该映射跳过二次路由、阶段 2 收窄至该单数据集生成 SQL，避免混合问题被二次路由误拒答。
3. **改造 `parseAgent` 与 `doParse`（311–423 行）**：
   - `doParse` 返回 `ParseResp`（或传递 `noMatchingDataSet` 标志）；
   - **阶段 1（规则/初始映射，327 行）**：若 `parseResp.isNoMatchingDataSet()` 且 `shouldRejectNoMatchingDataset(agent)` 且 `applyOutOfScopeRejection(parseContext)` 为 `true` → 直接 `return`，不再白耗后续 LLM 解析；
   - **阶段 2（LLM 解析，379 行）**：重建 `new ChatParseResp(...)` 时**迁移保留已有 `bizStatus`、`agentIntro`、`dataScopeIntro`、`requirementCoverages`**，防止旁路或前置状态丢失；
   - **阻断 `MapModeEnum.ALL` 重试（388–392 行）**：
     ```java
     if (llmParseResp.isNoMatchingDataSet()) {
         if (shouldRejectNoMatchingDataset(parseContext.getAgent())) {
             applyOutOfScopeRejection(parseContext);
         }
         return; // 严禁进入 MapModeEnum.ALL 变相兜底
     }
     if (parseContext.getResponse().getState().equals(ParseResp.ParseState.FAILED)) {
         queryNLReq.setSelectedParseInfo(null);
         queryNLReq.setMapModeEnum(MapModeEnum.ALL);
         doParse(queryNLReq, parseContext.getResponse());
     }
     ```
   - `parseOriginal` 251 行同步在重建 `ChatParseResp` 时保留已有 `bizStatus` 等字段。

### Phase 5：加固 `ErrorMsgRewriteProcessor` 与清理文档（`chat/server` + `.github/skills`）

1. **`ErrorMsgRewriteProcessor.java`**：
   - 保留 `NON_DATA_QUERY` / `OUT_OF_SCOPE` 返回 `false` 的守卫；
   - 收紧 `REWRITE_ERROR_MESSAGE_INSTRUCTION`：增加约束 `NEVER invent dataset, table, metric, or dimension names that do not appear in Examples or System Message. If the error indicates no matching dataset, simply tell the user the question is outside the available data scope.`。
2. **更新 `.github/skills/intent-recognition-coverage/SKILL.md`**：
   - 同步更新“实现前核对 #2”（不再保留非 preserve 流的多数据集 top-1 兜底）及 `tryDecompose` 守卫说明，避免文档与代码漂移。

---

## 落地顺序（分步执行）

1. **Step 1（底层契约与 Mapper）**：完成 Phase 1 + Phase 2 + Phase 3（`headless/api`、`headless/chat`、`headless/server`），先跑通 `headless` 模块编译与单测；
2. **Step 2（上层编排与改写防护）**：完成 Phase 4 + Phase 5（`chat/server`），打通 `parseAgent`、`tryDecompose`、`ErrorMsgRewriteProcessor` 全链路；
3. **Step 3（回归与端到端单测）**：更新既有兜底单测、补齐全部新增用例，运行 `mvn` 校验；
4. **Step 4（真实模型回归验证）**：用“杭州有多少辆出租车” / `"How many taxis are in Hangzhou?"`、真实业务单数据集问题、真实多数据集问题、追问及路由模型超时模拟 5 类场景做端到端抽检，确认零误拦与零误导改写。

---

## 验证与交付

```bash
mvn -o -pl headless/api,headless/chat,headless/server test -Dtest=AgentDataSetMapperTest
mvn -o -pl chat/server test -Dtest=NL2SQLParserTest,ChatQueryServiceImplTest,ErrorMsgRewriteProcessorTest
git diff --check
```

至少覆盖以下单元测试用例：

1. **`AgentDataSetMapperTest`**：
   - 非 preserve 流与 preserve 流下，LLM 返回 `[]` → `candidates` 为空、`noMatchingDataSet=true`、`dataSetRecallFailed=false`、`agentSelectedDataSetIds=null`，且前置 `EmbeddingMapper` 写入的 `mapInfo` 被清空；
   - LLM 不遵守 Prompt 返回低分候选（如 `score=10`）→ 同样判定 `noMatchingDataSet=true`、返回空候选、不伪造 top-1；
   - 多数据集 + LLM 输出非法/抛异常 → `dataSetRecallFailed=true`、`noMatchingDataSet=false`、`agentSelectedDataSetIds=null`（不伪造 `allDataSets.get(0)`，保留 `EmbeddingMapper`/`KeywordMapper` 供启发式接手）；
   - 单数据集 + 非 preserve + LLM 输出非法/抛异常 → 仍允许直通唯一数据集；但单数据集 + LLM 返回 `[]` → `noMatchingDataSet=true`、不直通；
   - `AGENT_TOP1_FALLBACK_ENABLE=true` 回滚开关开启时，恢复既有代码级兜底行为；
   - `BaseMapper` 在 `noMatchingDataSet=true` 时跳过 `KeywordMapper` / `AllFieldMapper`。
2. **`NL2SQLParserTest`**：
   - `parseAgent`（单数据集 & 未开启 `QUERY_DECOMPOSE` 的多数据集 Agent）收到 `ParseResp.noMatchingDataSet=true` → 直接置 `OUT_OF_SCOPE` + `agentIntro` + `dataScopeIntro`，**不触发 `MapModeEnum.ALL` 二次 `doParse`**；
   - `tryDecompose` 收到低分无匹配（`mapResp.isNoMatchingDataSet()=true`）→ 路由至 `OUT_OF_SCOPE`；
   - `tryDecompose` 原始候选非空但被 `allowedDataSetIds` 过滤变空 → 不误判为 `OUT_OF_SCOPE`；
   - `INTENT_ANALYSIS` 产出 `PARTIAL` 后进入 `tryDecompose` 且二次召回为空 → 不覆盖 `PARTIAL` 且**返回 `false`**（不短路产生空 `selectedParses`）；
   - `parseAgent` 在旁路模式（`INTENT_ANALYSIS` 写入 `bizStatus` 但 `intercept=false`）重建 `ChatParseResp` 后不丢失既有 `bizStatus`；
   - per-agent 显式 `INTENT_ANALYSIS.intercept=false` 时仍走旁路；老 Agent 未配置 `INTENT_ANALYSIS` 时按默认 `NO_MATCH_DATASET_REJECT_ENABLE=true` 正常拦截。
3. **`ErrorMsgRewriteProcessorTest`（新增）**：
   - `bizStatus` 为 `NON_DATA_QUERY` / `OUT_OF_SCOPE` 时 `accept` 返回 `false`，不调用模型；
   - 普通 `FAILED` 场景（`bizStatus=NONE`）正常进入改写，且 Prompt 包含禁止捏造不存在数据集名的约束。

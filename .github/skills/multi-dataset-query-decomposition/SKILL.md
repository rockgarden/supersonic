---
name: multi-dataset-query-decomposition
description: 优化、维护或扩展 SuperSonic 的多数据集问题拆解与语义解析链路（含意图/必要性前置判定、收敛前候选保留、子问题上下文隔离、分组响应、并行与依赖执行、兼容回退及端到端验证）。不复用或覆盖现有 REWRITE_MULTI_TURN；不把多个子查询等同于跨数据集 JOIN 或联合计算。
---

# 多数据集问题拆解与解析

## 目标与边界

### 目标

在 Agent 模式（`self-config.is-agent=true`）且显式启用 `QUERY_DECOMPOSE` 场景时，在普通 LLM 语义解析前通过拆解与分组解析链路处理多数据集/多步骤问题：

1. **单数据集 / 单次查询可覆盖的问题**：**不**通过 `QUERY_DECOMPOSE` 做常规重写，而是在允许数据集数 `< 2`、候选召回数 `< 2` 或 `QUERY_DECOMPOSE_NECESSITY` 判定单数据集单次查询可覆盖时干净跳过，直接走原有单数据集语义 SQL 解析链路；
2. **多数据集独立子问题**：将问题拆解为多个语义自包含的子问题，每个子问题绑定一个合法 `dataSetId`，在独立上下文中分别走现有单数据集解析链路生成可翻译、可执行的 S2SQL 候选；
3. **依赖型子问题**：解析阶段不执行，通过 `dependsOn`（前序子问题 1-based `id`）和 `dependencySlot` 挂载为 `pendingSubQuestions` 到上游子问题候选的 `parseInfo.properties`，由执行层在上游返回**单行结果**后提取 slot 回填并发起二次解析执行（最大递归深度 `MAX_DEPENDENCY_DEPTH = 2`）。

`QUERY_DECOMPOSE` 与 `REWRITE_MULTI_TURN` 职责边界：

- `REWRITE_MULTI_TURN` 只负责利用上一轮成功查询改写多轮问题，保留其现有行为和默认关闭状态；
- `QUERY_DECOMPOSE` 不复用 `REWRITE_MULTI_TURN` 的 prompt；如需同时启用多轮改写，应在独立的 `QueryNLReq` 副本上先完成多轮改写再执行拆解，避免修改用于展示与审计的原始问题文本；
- **已知注意事项**：当前 `NL2SQLParser.tryIntentAnalysis()` 中 `rewriteMultiTurnIfNeeded` 会在改写生效时修改 `parseContext.getRequest().setQueryText(...)` 并置 `skipRewriteMultiTurn=true`，而 `tryDecompose()` 中若多轮改写后拆解失败回退至 `parseAgent`，`parseAgent` 会再次调用 `rewriteMultiTurn`。后续优化需避免修改原始审计文本和重复改写。

### 现有交付契约

- **解析响应（`ChatParseResp`）**：除向后兼容的 `selectedParses`（所有子问题候选合并排序并重编 `parseId`）外，返回分组结构 `subQuestionGroups`（每组含 `subQuestionId`、`rewrittenQuestion`、`dataSetId`、`dependsOn`、`dependencySlot`、`status`、`errorMsg`、`candidateParses`）以及 `decompositionStatus`（`SUCCEEDED` / `PARTIAL` / `FAILED`）、`decompositionWarning`、`decompositionUncertain`；每个子问题候选在 `parseInfo.properties` 中记录 `subQuestionId`、`subQuestionText`、`originalQuestion`、`subQuestionGroups` 摘要及 `pendingSubQuestions`；
- **执行响应（单聚合 `QueryResult`）**：`ChatQueryServiceImpl.parseAndExecute` 与 `executeDecomposed`（REST：`POST /api/chat/query/executeDecomposed`）均返回**单个聚合 `QueryResult`**——以首个执行成功的分支（无成功则取首个分支）为主结果 `primary`，其余并行分支与依赖子结果统一放入 `primary.relatedResults`（`List<QueryResult>`）；每个分支携带 `subQuestionId`、`subQuestionText`、`subQuestionDataSetId`、`decompositionStatus`；
- **前端展示**：`webapp/packages/chat-sdk` 在 `/parse` 返回 `subQuestionGroups` 后单次调用 `executeDecomposed`，由 `DecompositionResults.tsx` 按 `subQuestionId` 递归归集 `primary` 与 `relatedResults` 分卡片展示，并明示结果独立展示、不做跨数据集汇总或对比。

### 明确不做

- **不做跨数据集 JOIN**：每个子问题生成独立 S2SQL，不合并为单条 SQL；
- **不做结果聚合/对比计算**：多条查询结果并列返回，不做维度对齐、指标合并或结论生成（`INTENT_ANALYSIS` 覆盖判定亦会将跨数据集对比/比例/JOIN 类需求标记为 `UNSUPPORTED`）；
- **不改变默认行为**：`QUERY_DECOMPOSE`、`QUERY_DECOMPOSE_NECESSITY`、`INTENT_ANALYSIS` 均默认关闭；非 Agent 模式、未启用、LLM 禁用、请求显式指定 `dataSetId`、用户指定 `selectedParse` 或标记为 `decompositionChild` 时，直接走原有链路。

### 成功判据

- 多数据集问题的每个独立子问题都能在其授权 `dataSetId` 下产出可翻译、可执行的解析候选；
- 任一子问题解析或执行失败不影响其他子问题，且部分失败或存在未完成依赖/覆盖不确定时，整体状态必须为 `PARTIAL`（或 `FAILED`），不得标为完整成功；
- 拆解失败、模型配置/超时缺失、候选不足或召回失败等异常路径全部可观测，不阻断解析、不静默回退到 `ModelProvider.DEMO_CHAT_MODEL` 预设端点。

### 边界声明

不得将互相补充的子问题伪装成可互换的候选答案，也不得声称用户已获得完整对比或聚合结果。如果业务明确要求跨数据集联合计算或对比结论，需另行设计多查询结果对齐、口径校验、权限合并与总结层；单靠当前拆解解析与并列执行流程不足以满足该要求。

### 当前实现状态

当前仓库已完成三阶段主体实现及配套能力（修改或扩展时基于现有代码演进，切勿重复造轮子或破坏既有契约）：

- **解析与前置判定**：`NL2SQLParser` 已实现 `INTENT_ANALYSIS`、`QUERY_DECOMPOSE_NECESSITY`、`QUERY_DECOMPOSE`（含 `normalizeSubQuestions`、`validateSubQuestions`、`validateChildFilters`、`parseSubQuestions`、`linkDependentSubQuestions`、`attachPendingSubQuestions`）；`AgentDataSetMapper` 已实现 `preserveDataSetCandidates` 模式、`DECOMPOSE_DATASET_MATCH_PROMPT` 与 `dataSetRecallFailed` 区分；`LLMRequestService` 已有 `getLlmReq(queryCtx, dataSetId, queryText)` 重载；`LLMSqlParser` 已修复重试链路的空值判断与 `ChatModelConfig` 拷贝隔离；
- **并行执行、持久化与前端**：`ChatQueryServiceImpl` 已实现 `executeDecomposed` 与 `executeSubQuestionGroups`（基于 `chatExecutor` 并行）、`saveQueryResult` 聚合持久化、`ChatContextRepositoryImpl` 分段锁防并发冲突，以及前端 `DecompositionResults.tsx` 分组渲染；
- **依赖子问题执行**：`ChatQueryServiceImpl.parseAndExecute(req, depth)` 已实现递归编排（`MAX_DEPENDENCY_DEPTH = 2`）、`executePendingSubQuestions` 与单行 `extractDependencySlot`；
- **示例与离线评估**：`launchers/standalone/.../S2MultiDataSetQueryDemo.java` 提供预置多数据集助手，`evaluation/model_eval/` 提供真实模型离线评估脚本。

## 实现前核对

1. **解析主链路（`chat/server` → `headless/server`）**：核对 `chat/server/.../parser/NL2SQLParser.java`、`util/QueryReqConverter.java`、`headless/server/.../facade/service/impl/S2ChatLayerService.java` 和 `utils/ChatWorkflowEngine.java`。
   - `NL2SQLParser.parse()` 先执行 `tryIntentAnalysis()`，再按 `parseContext.isAgentEnabled()` 分流：`true` 走 `parseAgent()`（先 `tryDecompose()`，回退时将 `requestedDatasets` 一次性传给 `doParse`）；`false` 走 `parseOriginal()`（按 `requestedDatasets` 逐个循环 `STRICT→MODERATE→LOOSE` 降级取每数据集 top-1）。`QUERY_DECOMPOSE` 仅在 `isAgentEnabled == true` 时生效。
2. **映射与数据集选择（`headless/chat`）**：核对 `headless/chat/.../mapper/AgentDataSetMapper.java`、`parser/llm/HeuristicDataSetResolver.java` 和 `ChatQueryContext.java`。
   - 普通模式下，多候选经 `refineBestDataset` 收敛到唯一数据集，`boostBestDataset` 仅对最佳数据集的 `SchemaElementType.DATASET` 匹配项做 `Math.min(similarity + 0.15, 1.0)`，裁剪其他数据集后写入 `agentSelectedDataSetIds`，`HeuristicDataSetResolver` 直接取 `agentSelectedDataSetIds.iterator().next()`；
   - 拆解/意图模式下，`QueryReqConverter.buildDecomposeQueryNLReq` 设置 `preserveDataSetCandidates=true`，`AgentDataSetMapper.doMap()` 切换至 `DECOMPOSE_DATASET_MATCH_PROMPT`，保存完整 `DataSetCandidateInfo` 快照到 `MapResp.dataSetCandidates`，**跳过**代码级 `allDataSets.get(0)` 兜底与 `refineBestDataset` 裁剪，并用 `dataSetRecallFailed` 区分"LLM 明确返回 `[]`（真实无匹配）"与"调用/解析异常（召回失败）"；
   - `ChatQueryContext(QueryNLReq)` 在 `selectedParseInfo` 非空时会预填 `mapInfo` 与 `similarDataSets`，`S2ChatLayerService.parse` 检测到 `mapInfo` 非空会直接从 `PARSING` 启动并绕过 `MAPPING`。
3. **LLM 解析、纠错、排序与执行入口**：核对 `LLMRequestService`、`LLMResponseService`、`LLMSqlParser`、`OnePassSCSqlGenStrategy`、`ChatWorkflowEngine.performTranslating`、`SemanticParseInfo.sort`、`ChatQueryRepositoryImpl.batchSaveParseInfo`、`ChatQueryServiceImpl`（`parseAndExecute`、`executeDecomposed`、`executeSubQuestionGroups`、`saveQueryResult`）、`SqlExecutor` 及 `ChatQueryController`。
   - 注意遗留风险点：`ChatWorkflowEngine.performTranslating()` 逐候选循环仍以最后一个候选结果覆写 `parseResult.state`（当前 `parseSubQuestions` 通过检查 `parse.getSqlInfo().getQuerySQL()` 规避，修改翻译汇总逻辑时需警惕）；`OnePassSCSqlGenStrategy.generate()` 会原地修改 `chatModelConfig` 的 `jsonFormat`/`jsonFormatType`（当前依赖 `NL2SQLParser.copyChatAppConfig` 隔离）。
4. **配置、版本管理与模块边界**：核对 `common/.../pojo/ChatApp.java`、`ModelProvider.java`、`chat/server/.../service/impl/AgentServiceImpl.java`、`headless/server/.../utils/ModelConfigHelper.java` 及前端 `webapp/packages/supersonic-fe/src/pages/Agent/AgentForm.tsx`。
   - `ChatApp.chatModelConfig` 为 `@JsonIgnore` 字段：`AgentServiceImpl.convert(AgentDO)` 在每次加载 Agent 时会合并 `ChatAppConfigDO`（`status="active"`）并为 `enable=true` 的应用查询 `chatModelService` 填充 `chatModelConfig`；
   - 模块依赖方向为 `chat-server → headless-server → headless-chat → headless-api`：`NL2SQLParser`（位于 `chat-server`）可访问 `ModelConfigHelper`，但 `headless/chat`（如 `AgentDataSetMapper`、`LLMSqlParser`）**绝不可**反向依赖 `headless-server`，必须从 `chatApp.getChatModelConfig()` 读取模型配置。

## 推荐流程

```text
ChatParseReq
  -> [可选] INTENT_ANALYSIS（默认关闭；识别非数据查询、提取原子需求并判定覆盖；拦截模式直接返回拒答）
  -> Agent 模式判断（parseAgent）与 decomposeSkipReason 检查
  -> 校验 QUERY_DECOMPOSE 模型配置完整（含 timeOut > 0）且允许数据集数 >= 2（或全部模型）
  -> 在独立 QueryNLReq 副本上执行多轮改写（若启用且未跳过）
  -> chatLayerService.map(preserveDataSetCandidates=true)：保留收敛前候选快照，不做代码兜底
  -> 授权白名单过滤候选；候选数 < 2 或 > MAX_DECOMPOSE_DATASETS(8) 时跳过并按需保留覆盖警告
  -> QUERY_DECOMPOSE_NECESSITY 必要性判定（含多问句防误杀；明确无需拆解则清除警告并干净回退）
  -> QUERY_DECOMPOSE 拆解（注入候选摘要 + 已确认需求覆盖清单）-> 规范化与严格校验
  -> 为每个无依赖子问题建立深拷贝 QueryNLReq 独立解析、翻译，按组保留 top-N（PARSER_SHOW_COUNT）
  -> 校验子问题 QueryFilters 兼容性；将依赖型子问题挂载到上游候选 properties["pendingSubQuestions"]
  -> 返回带 subQuestionGroups 与 decompositionStatus 的 ChatParseResp（全部无有效候选时回退原路径，筛选条件冲突除外）
  -> 执行层（parseAndExecute / executeDecomposed）：chatExecutor 并行执行无依赖组 top-1
     -> 上游单行结果提取 dependencySlot，替换 {{slot}}，以 decompositionChild=true 递归解析执行依赖分支（depth < 2）
     -> 聚合为单个主 QueryResult（含 relatedResults）持久化并更新上下文
```

### 1. 候选来源、召回保真与兼容回退

- 必须通过 `preserveDataSetCandidates=true` 在 `AgentDataSetMapper.doMap()` 收敛前采集 `DataSetCandidateInfo` 快照（含 `dataSetId`、`dataSetName`、`score`、`fallback`、`dataSetSchema`、`elementMatches`），不得等收敛后再从裁剪后的 `mapInfo` 反推。
- 拆解/意图召回流中禁止代码层伪造 `allDataSets.get(0)` 兜底候选；必须通过 `dataSetRecallFailed` 区分"LLM 明确返回空数组（真实无匹配）"与"LLM 异常/输出不可解析（召回失败）"。
- **警惕空集合语义**：当前 `Agent.getDataSetIds()` 在配置"全部模型（`-1L`）"和"未配置数据集"时均返回空集合，`SchemaServiceImpl.getSemanticSchema(emptySet)` 会拉取全部上线数据集，且 `NL2SQLParser` 过滤候选时将空 `allowedDataSetIds` 视为无限制。修改权限或数据集范围约束时，必须显式区分 `containsAllModel(-1L)`、未配置数据集、请求/Agent 交集为空以及当前用户未授权数据集，切勿将"空"一概当成无限制；模型输出须再次按同一白名单校验。
- `similarDataSets` 仅作相似数据集展示，不是拆解候选白名单；`agentSelectedDataSetIds` 是系统收敛结果，不代表用户选择；用户显式指定 `dataSetId` 或 `selectedParse` 时必须跳过拆解，保留用户选择边界。
- 候选数 `< 2` 只能说明候选不足或召回可能不完整：仅当存在非 fallback 候选且 `checkDecomposeNecessity` 明确判定无需拆解时才清除 `decompositionWarning`；否则保留覆盖提示，不得把候选不足宣称为单数据集完整覆盖。

### 2. 配置、版本管理与模型安全闸门

- `QUERY_DECOMPOSE`、`QUERY_DECOMPOSE_NECESSITY`、`INTENT_ANALYSIS` 在 `NL2SQLParser` 构造函数中注册到 `ChatAppManager`，均**默认关闭（`enable(false)`）**；旧 Agent 缺少对应 key 时保持关闭，表单打开/保存不得隐式开启；配置更新遵循 `ChatAppConfigDO` 版本与 `status="active"` 生效机制。
- 模型安全闸门：在调用 `ModelProvider.getChatModel(...)` 前，必须同时校验 `chatModelId != null`、`chatModelConfig != null`、`provider`、`baseUrl`、`modelName` 非空以及 `timeOut != null && timeOut > 0`，并按场景裁剪超时上限（拆解/数据集映射 `<= 30s`，必要性/意图判定 `<= 15s`）。
- 任一校验不通过时**绝不可**调用 `ModelProvider.getChatModel(...)` 或无参 `ModelProvider.getChatModel()`——`ModelProvider` 在配置缺失时会静默回退至硬编码的 `DEMO_CHAT_MODEL` 外部端点。应记录明确原因并安全回退（`AgentDataSetMapper` 在拆解路径抛异常由上游捕获回退）。公共 `ModelProvider` 移除 DEMO 回退另作独立安全改造，不作为本链路耦合项。
- 严格限制输入与 prompt 长度（问题 `<= 2000` 字符、拆解 prompt/输出 `<= 12000` 字符、必要性/意图 prompt `<= 4000` 字符），日志复用 `KeyPipelineLogUtils`，不输出密钥或无关敏感数据。

### 3. 拆解、规范化与严格校验

- 候选摘要（`buildCandidateSummary`）按 `score` 降序 + `dataSetId` 升序稳定输出每个候选的 `dataSetId`、`name`、`score`、`description` 以及按名称排序的指标/维度（含 `bizName`、`alias`、`description`）；若启用了 `INTENT_ANALYSIS`，将已确认 `SUPPORTED` 的需求覆盖清单追加进拆解 prompt。
- 输出结构（`List<SubQuestion>`）：
  - 每项必须包含从 `1` 开始连续编号的 `id`、`dataSetId`、`rewrittenQuestion`；
  - 依赖型子问题包含 `dependsOn`（上游子问题的 **1-based `id`**，必须为整数或 `null`，禁止数组，且满足 `1 <= dependsOn < id`）与 `dependencySlot`（上游结果中真实存在的列名），且 `rewrittenQuestion` 中必须且只能使用 `{{slot}}` 作为依赖占位符；
  - `normalizeSubQuestions` 会将 `{{<dependsOn>}}` 兼容替换为 `{{slot}}`，并在 slot 为空/占位符时尝试从上游问题推断常见列名。
- 严格整单校验（`validateSubQuestions`），任一不合法即判定拆解失败并回退，**不做静默过滤或截断**：
  - 列表非空且 `<= MAX_DECOMPOSE_SUBQUESTIONS(8)`；
  - `id` 严格连续（`1..N`），`dataSetId` 在候选白名单内，`rewrittenQuestion` 非空且 `<= 2000` 字符；
  - 允许同一 `dataSetId` 下有多个不同语义的子问题；但对 `(dataSetId, rewrittenQuestion.trim())` 完全重复的项**直接拒绝**（不静默去重）；
  - 禁止出现 `{{slot}}` 以外的任何 `{{...}}` 占位符；无 `dependsOn` 时禁止携带 `dependencySlot` 或 `{{slot}}`；
  - 存在 `dependsOn` 时，必须通过 `hasCompatibleDependency` 校验：上、下游 `DataSetSchema` 均存在名称/`bizName`/别名与 `dependencySlot` 兼容的字段，且该字段在上下游重写问题中均有提及。
- 请求筛选条件校验（`validateChildFilters`）：携带 `QueryFilters` 时逐子问题校验筛选字段是否在目标数据集 schema 中可唯一识别（不支持 `SQL_PART` 与 `EXISTS`）；无法确认的子问题标记 `cannotAnswerReason` 并失败，不得静默丢弃筛选条件；若因此导致全部子问题失败，返回 `state=FAILED`、`decompositionStatus="FAILED"` 而不静默回退。

### 4. 子问题解析与上下文隔离

- 每个无依赖子问题必须通过 `copyQueryRequest` + `copyChatAppConfig` 创建独立的 `QueryNLReq`、`dataSetIds`、`dynamicExemplars`、`ChatApp` 和 `ChatModelConfig` 深拷贝，绝不修改共享的 `ChatParseReq`、`ChatAppConfig` 或 `ChatModelConfig`。
- 子问题请求设置 `dataSetId` 与单元素 `dataSetIds`、`selectedParseInfo=null`、`contextParseInfo=null`、`decompositionChild=true`、`preserveDataSetCandidates=false`，并通过 `addDynamicExemplars` 按子问题文本独立召回示例，避免跨数据集示例与映射串扰。
- `LLMRequestService.getLlmReq(queryCtx, dataSetId, queryText)` 保留兼容重载，不修改 `queryCtx.request.queryText`；`LLMSqlParser` 重试时必须保持对 `chatApp`/`chatModelConfig`/`temperature` 的判空与拷贝隔离，防止 `temperature 0→0.5` 及 `OnePassSCSqlGenStrategy` 的 `jsonFormat` 修改泄漏到其他子问题；若新增其他 `SqlGenStrategy`，需同步校验其重试与配置隔离逻辑。
- 各子问题独立捕获异常，单子问题失败只标记对应 `SubQuestionGroup.GroupStatus.FAILED`，不阻断其他子问题；全部子问题无可执行候选（`querySQL` 非空）时，记录原因并回退原解析链路（带 `QueryFilters` 失败的场景除外），且回退前不得混入部分候选。
- 若拆解仅产出 1 个子问题，置 `decompositionUncertain=true` 并附加 `decompositionWarning`，提醒用户核对问题覆盖完整性。

### 5. 输出契约、执行编排、持久化与前端

- **按组截断与排序**：每个子问题组独立按 `PARSER_SHOW_COUNT` 保留 top-N 候选（`showCount <= 0` 时该组失败），不因全局截断丢失整个子问题；合并至 `selectedParses` 后再调用 `SemanticParseInfo.sort(allParses)` 统一分配唯一递增 `parseId`，供 `batchSaveParseInfo` 持久化与后续 `execute(parseId)` 定位。
- **依赖挂载与链式透传**：解析阶段将依赖型子问题挂载到**上游子问题分组**（`groups.get(dependsOn - 1)`，而非按 `dataSetId` 匹配）的候选 `properties["pendingSubQuestions"]`；若上游分组失败，依赖分组同步标记 `FAILED`；多级依赖（如 1→2→3）经 `linkDependentSubQuestions` 嵌套并在子解析返回时由 `attachPendingSubQuestions` 重新挂载。
- **并行与依赖执行（`ChatQueryServiceImpl`）**：
  - `parseAndExecute(req)`（直连执行）与 `executeDecomposed(req)`（前端二段式执行，须校验 `queryId`、`user`、`chatId`、`agentId`、`queryText` 归属并从持久化 `parseInfo.properties["subQuestionGroups"]` 还原分组）统一委托 `executeSubQuestionGroups`；
  - 对所有 `SUCCEEDED` 组取 top-1 候选，使用注入的 `chatExecutor`（有界 `ThreadPoolExecutor`）并发调用 `execute`，请求标记 `decompositionChild=true`；单分支执行或调度异常仅生成该分支失败 `QueryResult`，不影响其他分支；
  - 某分支执行成功且存在 `pendingSubQuestions` 时，由 `executePendingSubQuestions` 串行展开依赖：
    - 超过 `MAX_DEPENDENCY_DEPTH(2)` 直接标记 `FAILED`；
    - **上游返回多行（`queryResults.size() > 1`）时直接标记 `FAILED`**（拒绝任意取首行造成静默偏差）；
    - `extractDependencySlot`：若 `dependencySlot` 非空，依次按列名忽略大小写匹配、归一化列名匹配（去空格/`_`/`-`/`名称`/`name`）及页面/page 兼容匹配，均未命中返回 `null`（不回退第一列）；仅当 `dependencySlot` 为空时取首行首列；
    - slot 值为空或超过 `MAX_DEPENDENCY_SLOT_LENGTH(512)` 时标记 `QueryState.EMPTY` + `decompositionStatus="SKIPPED"`；
    - 替换 `{{slot}}` 后校验长度 `<= 2000` 且无残留占位符，构造同 `chatId`/`agentId`/`user`、携带目标 `dataSetId`、`queryFilters`、`pendingSubQuestions` 且 **`decompositionChild=true`**（防止再次触发拆解/意图拦截/推荐/覆盖上下文）的 `ChatParseReq`，递归调用 `parseAndExecute(childRequest, dependencyDepth + 1)`；
  - 汇总结果以首个 `SUCCESS` 分支为主 `QueryResult`，将其余并行分支与主分支依赖结果汇总至 `primary.relatedResults`；仅当 `!decompositionUncertain`、所有分支结果完整且所有分组（含 `PENDING` 依赖组）均 `SUCCEEDED` 时整体标为 `SUCCEEDED`，否则为 `PARTIAL`。
- **持久化与并发安全**：
  - 子分支执行因 `decompositionChild=true`：`ChatQueryRepositoryImpl.createChatQuery` 置 `queryState=0` 不污染会话历史列表，`SqlExecutor` 跳过 `ChatContext` 更新，`saveQueryResult` 跳过单分支写入，`QueryRecommendProcessor` 与 `ParseContext.needFeedback` 自动跳过；
  - 全部并行/依赖分支完成后，`executeSubQuestionGroups` 在 `dependencyDepth == 0` 时仅更新一次 `ChatContext`（`ChatContextRepositoryImpl` 以分段锁 + `DuplicateKeyException` 重试兜底并发安全），并以 `parseId = 1` 调用一次 `saveQueryResult` 将含完整 `relatedResults` 的聚合 `QueryResult` 序列化写入 `s2_chat_query.query_result`；历史回放可直接反序列化恢复所有分支。

## 验证与交付

按实际改动模块运行最小相关测试并编译（切勿仅跑 `headless/chat` 而遗漏 `chat/server` 或前端）：

- **后端测试与打包**（仓库根目录）：
  - 仅改 `headless/chat`：`mvn test -pl headless/chat -am`
  - 涉及解析/执行/持久化：`mvn test -pl headless/chat,chat/server -am -Dtest=AgentDataSetMapperTest,LLMRequestServiceTest,NL2SQLParserTest,ChatQueryServiceImplTest,AgentServiceImplTest,ChatContextRepositoryImplTest`
  - 模块编译验证：`mvn package -pl headless/chat,chat/server -am -DskipTests -Dspotless.skip=true`
- **前端测试与构建**（涉及 `webapp/packages/chat-sdk` 时）：
  - `cd webapp/packages/chat-sdk && CI=true npm test -- --watchAll=false DecompositionResults.test.tsx`
- **真实模型离线评估**（涉及提示词/判定阈值优化时，可选）：参考 `evaluation/model_eval/evaluate.py`，不要将单元测试中的 mock 模型结果称为真实模型端到端验证。

改动后至少确认覆盖以下场景：

1. **开关与兼容**：默认关闭、旧 Agent 缺 key、经版本配置开启后保存重载、非 Agent 模式、LLM 禁用、显式 `dataSetId`、用户指定 `selectedParse`、`decompositionChild=true`，关闭路径无额外模型调用；
2. **召回与边界**：`AgentDataSetMapper` 普通模式收敛（`refineBestDataset` + `boostBestDataset`）与 `preserveDataSetCandidates` 快照保留；LLM 返回 `[]`（`recallFailed=false`）vs 异常/非法输出（`recallFailed=true`）；授权白名单过滤、schema 缺失及候选数 `< 2` / `> 8`；
3. **拆解与校验**：`QUERY_DECOMPOSE_NECESSITY` 跳过与多问句防误杀；有效拆解、空输出、越权/无效 ID、非连续 ID、重复子问题拒绝、同数据集多子问题、`{{slot}}` 规范化与非法占位符、`hasCompatibleDependency` 校验、`validateChildFilters` 失败隔离、超时/配置缺失不触发 `DEMO_CHAT_MODEL`；
4. **上下文隔离**：原问题文本与共享 `ChatAppConfig`/`ChatModelConfig` 不被跨子问题污染；不同数据集的 `DateConf` 与动态示例互不覆盖；`LLMRequestServiceTest` 等已有测试保持通过；
5. **状态、持久化与并发**：全成功、部分失败、全失败、`decompositionUncertain` 警告、`subQuestionGroups` 与 `parseInfo.properties` 持久化、历史回放恢复、`s2_chat_context` 并发写入不冲突；
6. **端到端执行与前端**：多数据集并行子问题经 `parseAndExecute` 及 `parse`→`executeDecomposed` 返回聚合 `QueryResult`（含 `relatedResults`）与单分支失败隔离；依赖型子问题验证 `pendingSubQuestions` 挂载、单行 slot 回填、多行拒绝、空/超长 slot 跳过、`MAX_DEPENDENCY_DEPTH=2` 上限及链式依赖透传；前端 `DecompositionResults` 正确展示分组、警告与失败分支。

完成后明确说明实现边界、受影响模块、实际执行的命令与结果，以及未覆盖的真实外部模型或浏览器 UI 场景。

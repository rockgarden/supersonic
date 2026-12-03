# 意图与问题规划统一节点（Query Planner）执行计划

> **文档状态**：已结合第四轮静态核查修订（基于 `refactor` 分支 `693d35fb7`），按以下默认决策实施：
>
> 1. **配置 Key 策略**（默认采用）：新增统一主场景 `QUERY_PLANNER`，保留 `INTENT_ANALYSIS` / `QUERY_DECOMPOSE_NECESSITY` / `QUERY_DECOMPOSE` 作为老 Agent 兼容与高级 Prompt 覆写项。
> 2. **实施节奏**（默认采用）：按 `Phase 0 -> Phase 1A -> Phase 1B -> Phase 2` 完成后端验收后，再推进前端 `Phase 3` 与端到端 `Phase 4`。

## 本次实施与待验收

- 已接入 `QueryPlan` / `QueryPlanner` 统一入口，迁入意图分析、逐需求召回、覆盖与必要性判断、拆解规划及校验；`NL2SQLParser` 保留兼容调用入口和子问题解析执行，并实现主开关、单数据集多步、授权和旁路保护。
- 本次改动尚未拆分 Git 提交；若需要按阶段独立回滚，需先按 Phase 拆分和验证提交。
- 后端定向回归 **122 项通过**，含启动模块的离线 Maven 打包通过；前端生产构建和 Chat SDK 展示测试（6 项）通过，`git diff --check` 通过。全量 TypeScript 检查仍报仓库其他文件错误，修改的 `AgentForm.tsx` 未报告错误。
- 离线评估的 `legacy` / `planner` 桩模型自检通过，不能作为真实模型质量或延迟验收；后端验证命令使用 `-pl launchers/standalone -am -Dsurefire.failIfNoSpecifiedTests=false` 并包含本计划的定向测试类及 `QueryReqConverterTest`。
- 未配置真实模型离线评估文件，也未重启共享服务；误拦、漏拆、误拆、最终覆盖率和 P50/P95 门槛仍待真实模型及人工标注验证。

---

## 背景与目标

当前链路中，问题规划能力分散在 3 个独立 `ChatApp` 场景中：

- `INTENT_ANALYSIS`（意图识别 + 原子需求提取 + 覆盖判定）
- `QUERY_DECOMPOSE_NECESSITY`（拆解必要性判定）
- `QUERY_DECOMPOSE`（多数据集子问题拆解）

这带来三类结构性问题：

1. **配置组合爆炸**：3 个开关形成多种组合，用户容易漏开某一项（例如只开 `QUERY_DECOMPOSE` 导致“单数据集 + 部分超范围”问题不拆分）。
2. **职责重叠与状态夹缝**：需求切分、必要性判定、子问题拆解分属不同入口，中间态（如 `PARTIAL`）需要在两处逻辑间来回同步；且存在旁路 `intercept=false` 仍写入拒答 `bizStatus`、多轮改写前置导致闲聊触发 Schema 召回并污染原文、授权空集合与全量模型混淆等历史缺陷。
3. **重复上下文传递与维护成本高**：多处独立维护模型安全闸门、超时裁剪、Prompt 注入、告警覆盖与缓存复用。

### 理想形态目标

- **对外（Agent 配置 & 主链路编排）**：收口为一个统一节点 **`QueryPlanner`**（对外主开关 `QUERY_PLANNER`，辅以「拦截非数据查询与超范围问题」策略项及可选高级提示词覆盖）。
- **对内（单节点、授权前置、三阶段短链路，不揉成单次大 Prompt）**：
  1. **Step 0 跳过检查与授权范围解析（先于任何召回与改写）**：先校验跳过条件并解析显式三态 `AuthorizedScope`（`ALL_MODELS` / `RESTRICTED` / `NONE_CONFIGURED`），若为 `NONE_CONFIGURED` 或显式 `request.dataSetId` 交集为空，绝不触发带空集合的 `chatLayerService.map`。
  2. **Step 1 轻量意图快筛（无 Schema，先于多轮改写）**：判定 `DATA_QUERY / NON_DATA_QUERY / UNCERTAIN` 并提取原子需求；当 `intercept=true` 时，纯闲聊/问候（`NON_DATA_QUERY`）直接短路返回 Agent 简介，**零 Schema 召回、零多轮改写调用**。
  3. **可选多轮改写（仅 `DATA_QUERY / UNCERTAIN` 且授权范围非 `NONE_CONFIGURED` 时触发）**：在携带已解析 `AuthorizedScope` 的独立 `QueryNLReq` 副本上执行 `REWRITE_MULTI_TURN`（保留既有 `{{current_schema}}` / `{{history_schema}}` 模板兼容），通过 `ParseContext.rewrittenQueryText` 向下游传递有效文本，**不覆写 `request.queryText` 原文**；若改写文本变更则重跑一次 Step 1 需求提取；若改写文本未变更，**仅在单需求且文本与授权范围一致时**复用改写阶段 `MapResp`。
  4. **Step 2 召回与逐需求覆盖判定**：单需求 1 次召回、多需求逐项召回并合并快照，输出逐需求三态覆盖（`SUPPORTED / UNSUPPORTED / UNCERTAIN`），严禁把召回失败或 `UNCERTAIN` 误判为确认无匹配或完整覆盖。
  5. **Step 3 必要性分流与计划产出**：产出统一契约 `QueryPlan`——**全部 `SUPPORTED`（单候选或多候选均检查）**经必要性判定分流 `SINGLE_STEP` 或 `MULTI_STEP`（`QUERY_PLANNER` 路径下移除旧 `allowedDataSetIds.size() < 2` 提前跳过，支持单数据集多步与单数据集部分超范围拆解）；`PARTIAL` 进 `MULTI_STEP`；`UNCERTAIN` / 召回失败 / 候选超限保守回退 `FALLBACK` 且回退后不被二次覆盖为 `OUT_OF_SCOPE`。

```mermaid
flowchart TD
    Q["用户问题 (ChatParseReq)"] --> SCOPE{"Step 0A: 解析并校验 AuthorizedScope\n(先于跳过判断、改写与召回)"}
    SCOPE -->|"NONE_CONFIGURED"| NOCO["无可用数据集 (绝不触发空集召回)\n按 effectiveIntercept 决定 OUT_OF_SCOPE 或 FALLBACK(noMatch)"]
    SCOPE -->|"ALL_MODELS / RESTRICTED"| GUARD{"Step 0B: 跳过条件检查\n(非Agent/无LLM/子请求/\n指定dataSetId/已选Parse/未启用)"}
    GUARD -->|"满足任一跳过条件"| SKIP["QueryPlan: SKIPPED\n按 isAgentEnabled 走 parseAgent / parseOriginal"]
    GUARD -->|"进入规划"| S1["Step 1: 轻量意图分类 + 原子需求提取\n(无 Schema, 先于多轮改写)"]

    S1 -->|"NON_DATA_QUERY"| I1{"effectiveIntercept?"}
    I1 -->|"true (拦截)"| R1["QueryPlan: NON_DATA_QUERY (intercepted=true)\n写 bizStatus=NON_DATA_QUERY, 短路返回简介, 零召回"]
    I1 -->|"false (旁路)"| FB1["QueryPlan: FALLBACK (intercepted=false)\n仅记观测日志, bizStatus=NONE, 交普通解析"]

    S1 -->|"DATA_QUERY / UNCERTAIN"| MT["可选: 多轮改写 REWRITE_MULTI_TURN\n(携带 AuthorizedScope 独立副本, 原文不可变;\n文本变更则重提需求; 未变且单需求+同范围才复用 MapResp)"]
    MT --> S2["Step 2: 按授权范围召回 + 逐需求覆盖判定\n(单需求1次, 多需求逐项召回合并快照)"]

    S2 -->|"全部 UNSUPPORTED\n(且 !anyRecallFailed)"| I2{"effectiveIntercept?"}
    I2 -->|"true (拦截)"| R2["QueryPlan: OUT_OF_SCOPE (intercepted=true)\n写 bizStatus=OUT_OF_SCOPE, 短路返回数据范围简介"]
    I2 -->|"false (旁路)"| FB2["QueryPlan: FALLBACK (intercepted=false)\n不写拒答 bizStatus; 真实无匹配置 noMatchingDataSet -> FAILED"]

    S2 -->|"任一 UNCERTAIN / 召回失败 /\nStep1=UNCERTAIN / 候选超限"| FB3["QueryPlan: FALLBACK (uncertain=true)\n标 NEED_CLARIFICATION 告警, 下游禁止覆盖为 OUT_OF_SCOPE"]

    S2 -->|"全部 SUPPORTED\n(单候选或多候选均检查)"| NEC{"Step 3A: 必要性检查\ncheckDecomposeNecessity"}
    NEC -->|"单次 SQL 可覆盖"| FP["QueryPlan: SINGLE_STEP\n单候选复用 matchedSingleParse 直通 NL2SQL"]
    NEC -->|"需多步 (单数据集或多数据集)"| MP["QueryPlan: MULTI_STEP"]

    S2 -->|"PARTIAL\n(SUPPORTED + UNSUPPORTED)"| MP
    MP --> EXE["生成统一子任务列表 + 二次白名单校验\n(可执行子问题 + 显式超范围子问题)"]
    EXE --> PARSE{"parseSubQuestions 执行"}
    PARSE -->|"成功 (含局部超范围/依赖)"| DONE["返回 subQuestionGroups -> executeDecomposed"]
    PARSE -->|"筛选条件冲突且无可执行项"| FAILF["终态 FAILED (不静默回退)"]
    PARSE -->|"非筛选冲突的无可执行项"| FB4["保留拆解告警, 单次回退 parseAgent/parseOriginal\n(planned=true 禁止重入规划)"]
```

---

## 明确不做（边界约束）

- **不合并成单次大 Prompt**：绝不把意图分类、全量 Schema 路由、子问题重写、依赖槽位塞进一次 LLM 调用，避免上下文膨胀和中小模型失真。
- **不做跨数据集 JOIN 或结果汇总**：各可执行子问题仍独立生成 S2SQL 并列展示，跨库关联计算类需求仍标为 `UNSUPPORTED`。
- **不改写现有 `SchemaService` 的用户权限加载模型**：现有 [S2ChatLayerService.buildChatQueryContext](file:///Volumes/mini/git/supersonic-en/headless/server/src/main/java/com/tencent/supersonic/headless/server/facade/service/impl/S2ChatLayerService.java#L99-L107) 调用 `schemaService.getSemanticSchema(queryNLReq.getDataSetIds())` 按 Agent 配置的数据集 ID 集合加载在线 Schema（不带用户级过滤；用户数据权限仍由执行阶段 `S2DataPermissionAspect` 保障）。本计划严格围绕 Agent 授权范围边界收口，不超出范围改造底层 Schema 权限体系。
- **不破坏老 Agent 配置零迁移与历史数据回放**：旧版仅配置了 `INTENT_ANALYSIS` / `QUERY_DECOMPOSE` / `QUERY_DECOMPOSE_NECESSITY` 的 Agent 无需迁移数据库即可继续生效，历史 `s2_chat_query` 与 `s2_chat_app_config` 零迁移回放。（注：Phase 1B 的 4 项安全/语义缺陷修复作用于共享 `QueryPlanner` 内核，详见「兼容性边界与分层回滚」说明。）
- **不改动 `ModelProvider` 公共兜底逻辑**：延续现有模型安全闸门（缺 `chatModelId` / `provider` / `baseUrl` / `modelName` / `timeOut <= 0` 时安全回退，绝不静默调用 `DEMO_CHAT_MODEL`）。

---

## 核心执行语义契约

### 1. 授权范围前置解析（三态 `AuthorizedScope`）

- **执行时机**：在跳过规划判断之前及**任何 `chatLayerService.map` 召回（包括 `REWRITE_MULTI_TURN` 内部映射）之前**完成解析并校验；显式 `dataSetId`、`selectedParse.dataSetId` 和子请求的数据集均须核验，校验不通过时不得进入旧解析路径。非 Agent 模式保留原语义。
- **三态定义**（消除 [Agent.java:99-115](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/agent/Agent.java#L99-L115) 中 `-1L` 与空集合均返回 `emptySet()` 的歧义）：
  1. `ALL_MODELS`：`Agent.containsAllModel(agent.getDataSetIds(AgentToolType.DATASET)) == true`（`-1L`），对应 Agent 绑定全量在线数据集范围（[SchemaServiceImpl.getSemanticSchema](file:///Volumes/mini/git/supersonic-en/headless/server/src/main/java/com/tencent/supersonic/headless/server/service/impl/SchemaServiceImpl.java#L154-L156) 加载全部在线数据集，数据范围简介不枚举内部数据集；用户级权限仍由执行阶段 `S2DataPermissionAspect` 兜底）；
  2. `RESTRICTED(allowedIds)`：显式非空白名单；显式 `request.dataSetId` 交集为空时由 [QueryReqConverter.validateRequestDataSetId](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/util/QueryReqConverter.java#L43-L57) 拒绝；召回过滤与 `validateSubQuestions` 对 LLM 输出的每个 `subQuestion.dataSetId` 均做二次白名单校验；
  3. `NONE_CONFIGURED`：非全量模型且未配置任何数据集——**严禁误当成 `ALL_MODELS` 放行全库**，直接终止规划并按无可用数据集处理（不触发 `REWRITE_MULTI_TURN` 或 Step 2 的空集 `chatLayerService.map`，也不允许显式 `request.dataSetId` 越权绕过）。

### 2. 识别结果与实际拦截解耦（贯穿解析、执行、持久化、回放与前端）

- **`QueryPlan` 字段区分**：
  - `detectedBizStatus`（内部识别出的业务状态：`NONE` / `NON_DATA_QUERY` / `OUT_OF_SCOPE` / `PARTIAL` / `NEED_CLARIFICATION`）
  - `blocked`（是否满足业务拒答条件：`NON_DATA_QUERY`、全 `UNSUPPORTED` 或 `NONE_CONFIGURED`）
  - `intercepted`（`= blocked && effectiveIntercept`，是否执行实际拦截）
- **消费端一致规则**：
  - **`intercepted == true`**：`NL2SQLParser.parse()` 向 `ChatParseResp` 写入 `bizStatus = NON_DATA_QUERY / OUT_OF_SCOPE`、`agentIntro`、`dataScopeIntro` 并短路返回；[ChatQueryServiceImpl.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/service/impl/ChatQueryServiceImpl.java#L206-L208) / [L438-L445](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/service/impl/ChatQueryServiceImpl.java#L438-L445) 按 `isBusinessRejection(bizStatus)` 持久化并短路执行，[ErrorMsgRewriteProcessor.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/processor/parse/ErrorMsgRewriteProcessor.java#L57-L59) 跳过改写，前端 [ChatItem/index.tsx](file:///Volumes/mini/git/supersonic-en/webapp/packages/chat-sdk/src/components/ChatItem/index.tsx#L393-L394) / [L665-L679](file:///Volumes/mini/git/supersonic-en/webapp/packages/chat-sdk/src/components/ChatItem/index.tsx#L665-L679) 渲染拒答卡片，历史回放完全一致。
  - **`intercepted == false`（旁路/观测模式）**：只在 `QueryPlan` 与 `keyPipelineLog` 记录 `detectedBizStatus` 与 `intercepted=false`，**严禁向 `ChatParseResp.bizStatus` 写入 `NON_DATA_QUERY` / `OUT_OF_SCOPE`**（保持 `NONE`），避免被 `ChatQueryServiceImpl` 二次拦截/持久化拒答结果或被前端误渲染为拒答卡片：
    - **闲聊旁路**：交由下游 `parseAgent` / `parseOriginal` 继续按既有普通 NL2SQL 路径处理（下游可自行执行常规映射与解析，不再要求旁路后零召回）；
    - **真实无匹配旁路**：置 `parseContext.setNoMatchingDataSet(true)`，下游 `parseAgent` 直接以 `ParseState.FAILED`（“未找到与问题相关的数据集…”）返回，避免重复调用路由或强行编造 SQL。
  - 非拒答提示态（`PARTIAL` / `NEED_CLARIFICATION`）不触发 `isBusinessRejection`，按现有语义透传到 `ChatParseResp` 与 `parse.properties`。

### 3. 多轮改写顺序、`effectiveQueryText` 传递与缓存复用限定

- **顺序调整**：`Step 0B AuthorizedScope` → `Step 1 无 Schema 轻量意图快筛` → `可选 REWRITE_MULTI_TURN`。
  - Step 1 Prompt 规则明确“若语句简短、缺少主体或带有追问/指代倾向（如‘按部门呢？’‘去年呢？’），返回 `UNCERTAIN` 而非 `NON_DATA_QUERY`”。
  - 当 `intercept=true` 时，纯闲聊/问候（`NON_DATA_QUERY`）在 Step 1 直接短路，**即使开启 `REWRITE_MULTI_TURN` 且存在历史 SQL，整条链路仍保持 0 次 Schema 召回、0 次多轮改写调用**。
  - 仅 `DATA_QUERY / UNCERTAIN` 且授权范围非 `NONE_CONFIGURED` 时才触发改写（在携带 `AuthorizedScope` 与 `preserveDataSetCandidates=true` 的独立 `QueryNLReq` 副本上执行，保留 `{{current_schema}}` / `{{history_schema}}` 模板兼容）。
- **下游全链路传递（保留原文不可变）**：
  - `parseContext.getRequest().getQueryText()` **全程只读不改写**，保障审计日志、`SemanticParseInfo.properties["originalQuestion"]`（[NL2SQLParser.java:2227](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L2227)）与执行校验始终使用用户原文。
  - 在 [ParseContext.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/pojo/ParseContext.java) 新增 `rewrittenQueryText` 与 `resolveEffectiveQueryText()`。
  - 在 [QueryReqConverter.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/util/QueryReqConverter.java#L19-L31) 的 `buildQueryNLReq(parseContext)` 中统一设置 `queryNLReq.setQueryText(parseContext.resolveEffectiveQueryText())`，贯通 Stage 1 映射、Stage 2 LLM SQL 生成以及 `addDynamicExemplars` 示例召回。
  - 已尝试改写后，无论成功、文本不变或失败，均标记本请求已处理多轮改写；下游不得再次调用改写，失败时保留原文并记录告警。
- **改写阶段 `MapResp` 缓存复用严格边界**（必须同时满足 4 项，缺一不可）：
  1. 改写请求以 `preserveDataSetCandidates=true` 且同一 `AuthorizedScope`（同 `dataSetIds`）构造；
  2. 改写后文本与原文完全一致（文本未变化）；
  3. Step 1 产出的原子需求数 **`requirements.size() == 1`**（单需求整句召回）；
  4. 缓存校验键 `(queryText, authorizedDataSetIds)` 完全一致。
  - **当 `requirements.size() > 1` 时严禁复用整句改写快照**，必须按每条原子需求分别调用 `chatLayerService.map` 并合并快照。

### 4. Step 2 → Step 3 完整决策真值表与回退防二次拒答规则

按以下优先级使分支互斥：授权/显式拒绝与跳过 → 使用最终意图结果（改写发生时使用重提结果）→ 任一不确定或召回失败 → 全部不支持 → 候选超限 → 部分支持 → 全部支持时必要性判定。必要性模型无效输出不得作为明确无需拆解。

| 输入条件                                                                                                               | `QueryPlan.PlanType`                 | `ChatParseResp.bizStatus`           | 下游动作与告警                                                                                                                                  |
| :--------------------------------------------------------------------------------------------------------------------- | :----------------------------------- | :---------------------------------- | :---------------------------------------------------------------------------------------------------------------------------------------------- |
| 命中跳过条件（非 Agent / 无 LLM / 拆解子请求 / 显式 `dataSetId` / 已有 `selectedParse` / 未启用任何规划或旧拆解开关）  | `SKIPPED`                            | `NONE`                              | 按 `isAgentEnabled ? parseAgent : parseOriginal` 原路执行                                                                                       |
| `AuthorizedScope == NONE_CONFIGURED`                                                                                   | `OUT_OF_SCOPE` / `FALLBACK`          | `intercepted ? OUT_OF_SCOPE : NONE` | 绝不触发空集召回；拦截则短路返回数据范围简介，旁路则置 `noMatchingDataSet=true` 返回 `FAILED`                                                   |
| Step 1 = `NON_DATA_QUERY` 且 `effectiveIntercept=true`                                                                 | `NON_DATA_QUERY`                     | `NON_DATA_QUERY`                    | 短路返回 Agent 简介，零召回                                                                                                                     |
| Step 1 = `NON_DATA_QUERY` 且 `effectiveIntercept=false`                                                                | `FALLBACK`                           | `NONE`                              | 仅记观测日志，交普通解析路径处理                                                                                                                |
| Step 2 全部 `UNSUPPORTED`（`!anyRecallFailed`，含真实无匹配 / 最高真实分 ≤ 20 / 跨库计算）且 `effectiveIntercept=true` | `OUT_OF_SCOPE`                       | `OUT_OF_SCOPE`                      | 短路返回数据范围简介                                                                                                                            |
| Step 2 全部 `UNSUPPORTED` 且 `effectiveIntercept=false`                                                                | `FALLBACK`                           | `NONE`                              | 不写拒答 `bizStatus`；真实无匹配时置 `noMatchingDataSet=true` 使 `parseAgent` 直接返回 `FAILED`                                                 |
| Step 1 = `UNCERTAIN` / 全量或部分召回失败 / 任一需求 `CoverageState.UNCERTAIN`（含 fallback 或分数 `(20, 60)`）        | `FALLBACK`                           | `NEED_CLARIFICATION`                | **标记 `planUncertain=true` 告警并回退普通解析；下游 `parseAgent` 严禁将 `NEED_CLARIFICATION`（或 `planUncertain=true`）覆盖为 `OUT_OF_SCOPE`** |
| 全部 `SUPPORTED`（**单候选或多候选**）且 `checkDecomposeNecessity == false`                                            | `SINGLE_STEP`                        | `NONE`                              | 清空拆解告警；单非 fallback 候选时复用 `matchedSingleParse` 直通普通 NL2SQL                                                                     |
| 全部 `SUPPORTED`（**单候选 `candidates.size() == 1`**）且 `checkDecomposeNecessity == true`                            | `MULTI_STEP`（`QUERY_PLANNER` 路径） | `NONE`                              | 进入单数据集多步拆解（拆分为绑定同一 `dataSetId` 的多个子问题）；老 Agent 仅开 `QUERY_DECOMPOSE` 时保持原兼容回退并保留告警                     |
| 全部 `SUPPORTED`（**多候选 `2..MAX`**）且 `checkDecomposeNecessity == true`                                            | `MULTI_STEP`                         | `NONE`                              | 生成拆解子任务列表并做二次白名单校验后执行 `parseSubQuestions`                                                                                  |
| 全部 `SUPPORTED` 且 `candidates.size() > MAX_DECOMPOSE_DATASETS`                                                       | `FALLBACK`                           | `NONE`                              | 超出上限不拆解，附提示并回退普通解析                                                                                                            |
| `PARTIAL`（`hasSupported && hasUnsupported` 且无 `UNCERTAIN`）                                                         | `MULTI_STEP`                         | `PARTIAL`                           | 单候选走 `decomposePartialSingleCandidate`，多候选走拆解 + `appendUnsupportedSubQuestions`                                                      |

- **不确定回退的下游保护规则**（修正 [NL2SQLParser.applyOutOfScopeRejection](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L1562-L1577) 既往把 `NEED_CLARIFICATION` 覆写为 `OUT_OF_SCOPE` 的隐患）：
  - 当 `ParseContext` 记录了 `planUncertain == true`（由 `Step 1 UNCERTAIN`、召回失败或 `CoverageState.UNCERTAIN` 触发回退）时，下游 `parseAgent` Stage 1 / Stage 2 即使遇到 `noMatchingDataSet`，**禁止调用 `applyOutOfScopeRejection` 将其转为 `OUT_OF_SCOPE` 拒答**，而是保持 `NEED_CLARIFICATION`（或返回普通 `FAILED` 提示）。
- **单授权数据集路径放开**：
  - 在 `QUERY_PLANNER` 启用路径下，**移除原 `tryDecompose` 的 `allowedDataSetIds.size() < 2` 提前跳过**（[NL2SQLParser.java:584-588](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L584-L588)），使单数据集 Agent 同样支持意图拦截、单数据集部分超范围拆解及单数据集多步拆解；仅当老 Agent 未开启 `QUERY_PLANNER` 且仅开启旧 `QUERY_DECOMPOSE`（无 `INTENT_ANALYSIS`）时保留原有 `< 2` 跳过以维持旧行为。

### 5. `parseSubQuestions` 拆解执行结果契约（失败两条明确路径）

对应现有 [NL2SQLParser.parseSubQuestions](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L2239-L2256)，明确 `MULTI_STEP` 执行后的三态结果（`SubQuestionParseOutcome`）：

1. **`SUCCEEDED`（含局部失败/超范围/依赖挂载）**：至少产生 1 个可执行 `SemanticParseInfo`，写入 `subQuestionGroups` 与 `decompositionStatus`（`SUCCEEDED` / `PARTIAL`），结束解析。
2. **`TERMINAL_FAILED`（筛选条件冲突，严禁静默回退）**：`allParses` 为空且 `originalRequest.getQueryFilters()` 非空时，置 `state=FAILED`、`decompositionStatus="FAILED"` 与具体错误说明并**直接结束**，绝不回退 `parseAgent`（防止丢弃或错用筛选条件）。
3. **`FALLBACK_ALLOWED`（非筛选冲突的无可执行候选）**：如所有可执行子问题均未产出合法 SQL 且无外部筛选冲突，保留 `decompositionWarning`（“拆解未完成，已使用原有解析”），由 `NL2SQLParser.parse()` **单次回退到 `isAgentEnabled ? parseAgent : parseOriginal`**（依赖 `parseContext.isPlanned() == true` 保证不再重入规划）。

全部明确不支持的需求必须有显式说明；若可执行项与不支持项合计超过上限，禁止静默截断：回退并保留不完整告警，或安全输出所有不支持项，不得标记完整成功。

### 6. 两套拦截策略优先级（`PlannerConfigResolver`）

1. **意图/覆盖拦截开关**（Step 1 `NON_DATA_QUERY`、Step 2 全 `UNSUPPORTED`、`NONE_CONFIGURED`）：
   `QUERY_PLANNER.intercept`（当 `QUERY_PLANNER` 启用且显式非空） → `INTENT_ANALYSIS.intercept`（显式非空） → 全局参数 `s2.parser.intent-analysis.intercept`（默认 `false`）。
2. **路由确认真实无匹配拒答开关**（`shouldRejectNoMatchingDataset`）：
   `QUERY_PLANNER.intercept`（仅启用且显式非空） → `INTENT_ANALYSIS.intercept`（显式非空） → `QUERY_DECOMPOSE.intercept`（显式非空） → 全局参数 `s2.parser.no-match-dataset.reject.enable`（默认 `true`） → 全局参数 `s2.parser.intent-analysis.intercept` → 默认 `true`。

---

## 分阶段执行计划

### Phase 0：前置测试基线修正（独立提交/验收）

> 目标：在不动任何生产逻辑前，先让现有测试基线 100% 绿灯，避免基线失败掩盖后续重构引入的差异。

1. 修复 [NL2SQLParserTest.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L425) 和 [L548-L555](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L548-L555) 两处既有 `logModelCall`→`logTimedCall` 断言滞后问题。
2. 独立验收命令（适配 Surefire 3.5.2，显式关闭无匹配测试报错）：
   `mvn test -pl headless/chat,chat/api,chat/server -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=AgentDataSetMapperTest,NL2SQLParserTest,AgentParsingFallbackTest,ChatQueryServiceImplTest,AgentServiceImplTest`

---

### Phase 1A：100% 行为等价的结构抽出（`QueryPlan` + `QueryPlanner`）

> 目标：先把分散在 [NL2SQLParser.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java)（2446 行）中的意图分析、覆盖判定、必要性判定、拆解规划收敛到 `QueryPlanner` 与 `QueryPlan`，**暂不改配置 Key、前端或既有业务语义**，确保重构本身 100% 等价可测。

1. **新增统一规划结果模型**（`chat/api`）：
   - 新建 `chat/api/src/main/java/com/tencent/supersonic/chat/api/pojo/QueryPlan.java`：
     - `PlanType` 枚举：`SKIPPED`、`NON_DATA_QUERY`、`OUT_OF_SCOPE`、`SINGLE_STEP`、`MULTI_STEP`、`FALLBACK`。
     - 统一承载：`detectedBizStatus`、`blocked`、`intercepted`、`uncertain`、`warning`、`effectiveQueryText`、`agentIntro`、`dataScopeIntro`、`requirements`、`requirementCoverages`、`matchedSingleParse`、`noMatchingDataSet`、`subQuestions`。
2. **新建规划编排组件**（`chat/server`）：
   - 新建 `chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/QueryPlanner.java`，迁出意图分析、覆盖判定、必要性判定、子问题拆解与校验，并统一收口 `validateModelConfig` 与超时上限裁剪。
3. **主入口唯一化、`parseSubQuestions` 结果分流与防重入**：
   - [NL2SQLParser.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L287-L326)：`parse()` 成为 `QueryPlanner.plan(parseContext)` 的**唯一入口**，按 `plan.getType()` 分流：
     - `NON_DATA_QUERY` / `OUT_OF_SCOPE`（且 `plan.isIntercepted()`）→ 短路返回拒答响应；
     - `MULTI_STEP` → 调用 `parseSubQuestions(...)`，严格按「契约 §5」处理 `SUCCEEDED`、`TERMINAL_FAILED`（筛选冲突直接结束不回退）、`FALLBACK_ALLOWED`（保留告警并单次回退 `parseAgent` / `parseOriginal`）；
     - `SKIPPED` / `SINGLE_STEP` / `FALLBACK` → **完整保留 `parseContext.isAgentEnabled() ? parseAgent(parseContext) : parseOriginal(parseContext)` 分流**，复用 `plan.getMatchedSingleParse()`。
   - **从 `parseAgent()`（[L324](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L324)）和 `parseOriginal()`（[L168](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java#L168)）中彻底移除 `tryDecompose(...)` 调用**，并在 [ParseContext.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/main/java/com/tencent/supersonic/chat/server/pojo/ParseContext.java) 增加 `planned` 幂等标记，确保 `FALLBACK` / `FALLBACK_ALLOWED` 绝不重复执行规划/拆解/召回。
4. **阶段验收**：
   - 迁移 [NL2SQLParserTest.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L1606) / [L1653](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L1653) 中直接调 `parseAgent` 测旧 `tryDecompose` 的用例改走 `parse()` 或 `QueryPlannerTest`；新增「`FALLBACK` 只规划一次」「`parseSubQuestions` 筛选冲突不静默回退 vs 普通失败单次回退」用例，确保全量测试 100% 通过。

---

### Phase 1B：核心执行语义与边界缺陷修正

> 目标：在结构已收口且绿灯的基础上，集中落地核查发现的执行语义缺陷修正并逐项单测验证，与等价重构彻底解耦。

1. **授权范围前置解析（`AuthorizedScope` 三态）**：
   - 在 Step 0B（任何改写与召回之前）解析 `ALL_MODELS` / `RESTRICTED` / `NONE_CONFIGURED`，补充 `NONE_CONFIGURED` 零召回、显式 `dataSetId` 越权拒绝与 `validateSubQuestions` 二次白名单校验单测。
2. **`intercept=false` 全链路解耦**：
   - 落地 `detectedBizStatus` 与 `intercepted` 分离，旁路模式不向 `ChatParseResp.bizStatus` 写入拒答态。
   - 更新 [NL2SQLParserTest.java](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L1086) / [L1250-L1295](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L1250-L1295) / [L1499-L1547](file:///Volumes/mini/git/supersonic-en/chat/server/src/test/java/com/tencent/supersonic/chat/server/parser/NL2SQLParserTest.java#L1499-L1547) 旧旁路断言；在 `ChatQueryServiceImplTest` 新增：
     - 闲聊旁路（`intercept=false`）：不持久化拒答、不触发拒答短路、交下游普通解析执行；
     - 真实无匹配旁路（`intercept=false`）：不持久化拒答、`bizStatus=NONE`、`parseAgent` 直接返回 `FAILED` 且不重复路由。
3. **Step 1 先于多轮改写 + `effectiveQueryText` 贯通 + 改写缓存限定**：
   - 落地契约 §3，新增单测：
     - 启用 `REWRITE_MULTI_TURN` + 历史 SQL + `intercept=true` 时发送“你好” → `chatLayerService.map` 次数 = 0、改写模型调用 = 0；
     - 多轮追问改写后：`request.queryText` 保持原文不变，Stage 1 映射、`addDynamicExemplars`、Stage 2 `doParse` 均收到改写文本；
     - 改写未变且**单需求 + 同范围**时复用 `MapResp`（1 次召回）；改写未变但**多需求（`requirements.size() > 1`）**时严禁复用整句快照，逐需求分别召回。
4. **不确定回退防二次拒答 + 决策矩阵完备化**：
   - 落地 `planUncertain == true` 时下游 `parseAgent` 禁止覆盖为 `OUT_OF_SCOPE` 的保护规则并补充单测；
   - 补齐 `UNCERTAIN`、全量/部分召回失败、多候选必要性检查的 `QueryPlannerTest` 用例。

---

### Phase 2：配置契约收口（引入 `QUERY_PLANNER` 主场景 + 平滑兼容老 Key）

> 目标：在后端配置层引入统一主场景 `QUERY_PLANNER`，同时保持对旧 Key（`INTENT_ANALYSIS`、`QUERY_DECOMPOSE_NECESSITY`、`QUERY_DECOMPOSE`）的配置向后兼容。

1. **注册统一主场景**（`headless/api`、`chat/server`、`headless/server`）：
   - 在 [QueryNLReq.java](file:///Volumes/mini/git/supersonic-en/headless/api/src/main/java/com/tencent/supersonic/headless/api/pojo/request/QueryNLReq.java#L24) 定义 `APP_KEY_QUERY_PLANNER = "QUERY_PLANNER"`（保留 `APP_KEY_QUERY_DECOMPOSE` 常量兼容）。
   - 注册 `QUERY_PLANNER`（默认 `enable(false)`），其 `chatModelId` 作为主规划模型，`intercept` 控制非数据查询 / 全超范围是否短路拒答；检查 [ChatModelController.java](file:///Volumes/mini/git/supersonic-en/headless/server/src/main/java/com/tencent/supersonic/headless/server/rest/ChatModelController.java#L63-L84) 按需透传默认 `intercept`。
   - 保留 `INTENT_ANALYSIS`、`QUERY_DECOMPOSE_NECESSITY`、`QUERY_DECOMPOSE` 作为**可选高级提示词/模型覆写项**（仅当显式开启时覆写，否则继承 `QUERY_PLANNER`）。
2. **兼容解析器 `PlannerConfigResolver` 与单数据集放开**：
   - 若 Agent 显式启用 `QUERY_PLANNER`：三步骤默认均生效，移除 `allowedDataSetIds.size() < 2` 提前跳过并启用单候选多步 `MULTI_STEP`；拦截开关严格遵循契约 §6 两套优先级链。
   - 若 Agent 未启用 `QUERY_PLANNER`（老 Agent）：按原有旧 Key 各自开关运行。
3. **适配 `AgentDataSetMapper` 全路径模型解析**：
   - [AgentDataSetMapper.java](file:///Volumes/mini/git/supersonic-en/headless/chat/src/main/java/com/tencent/supersonic/headless/chat/mapper/AgentDataSetMapper.java#L1001-L1017)：统一抽取 `resolveRoutingApp(Map<String, ChatApp>)`（启用的 `QUERY_PLANNER` → 启用的 `QUERY_DECOMPOSE` → 启用的 `INTENT_ANALYSIS`），**同时覆盖 `preserveDataSetCandidates=true`、`decompositionChild=true` 以及普通 Agent 路由分支**，确保仅启用新规划或旧意图场景时召回与子问题解析正常；所有候选模型均通过安全校验。
4. **更新预置 Demo**：
   - [S2MultiDataSetQueryDemo.java](file:///Volumes/mini/git/supersonic-en/launchers/standalone/src/main/java/com/tencent/supersonic/demo/S2MultiDataSetQueryDemo.java#L63-L64)：预置多数据集助手直接启用 `QUERY_PLANNER`（并设 `intercept=true`）。
5. **后端阶段验收**：
   - 补齐 `AgentDataSetMapperTest`（含 **`isDecompositionChild()=true && isPreserveDataSetCandidates()=false` 且仅启用 `QUERY_PLANNER`** 用例）、`AgentServiceImplTest`、`QueryPlannerTest` 新老配置兼容矩阵（含单授权数据集多步与部分超范围拆解、两套拦截优先级组合）。

---

### Phase 3：前端 Agent 配置页收敛与可观测性增强

> 目标：在管理端将“问题理解中的意图分析”与“数据集规划中的拆解”收敛为单一主开关 + 高级提示词入口，消除配置割裂（并避免 `QUERY_PLANNER` 落入 `ungroupedChatApps`「其他场景」）。

1. **收敛 `AgentForm.tsx` 流水线分组**：
   - [AgentForm.tsx](file:///Volumes/mini/git/supersonic-en/webapp/packages/supersonic-fe/src/pages/Agent/AgentForm.tsx#L46-L67)：
     - 「问题理解」保留 `REWRITE_MULTI_TURN`（多轮对话改写）；
     - 「数据集规划」升级为「**意图与问题规划**」，主场景展示 `QUERY_PLANNER`（单个主开关 + 应用模型选择 + 「拦截非数据查询与超范围问题」`intercept` 开关）；
     - 复用现有 `pipelineDependencyAdvanced` 交互样式（[L642-L658](file:///Volumes/mini/git/supersonic-en/webapp/packages/supersonic-fe/src/pages/Agent/AgentForm.tsx#L642-L658)），将 `INTENT_ANALYSIS`、`QUERY_DECOMPOSE_NECESSITY`、`QUERY_DECOMPOSE` 收纳到「高级提示词配置」子视图中。
   - **老 Agent 打开/保存兼容**：老 Agent 若仅开启旧 `QUERY_DECOMPOSE` 或 `INTENT_ANALYSIS`，表单打开时保持原状态、不隐式开启 `QUERY_PLANNER`，并提供清晰提示/一键迁移入口（可选）。
2. **统一日志与前端执行展示**：
   - `keyPipelineLog` 统一记录 `[QUERY_PLANNER:INTENT]`、`[QUERY_PLANNER:NECESSITY]`、`[QUERY_PLANNER:DECOMPOSE]` 及最终 `QueryPlan(type, detectedBizStatus, intercepted, subQuestionCount, costMs)` 汇总日志。
   - [DecompositionResults.tsx](file:///Volumes/mini/git/supersonic-en/webapp/packages/chat-sdk/src/components/ChatItem/DecompositionResults.tsx) 与 [ChatItem/index.tsx](file:///Volumes/mini/git/supersonic-en/webapp/packages/chat-sdk/src/components/ChatItem/index.tsx) 保持拆解卡片、超范围卡片、拒答卡片与历史回放行为一致。

---

### Phase 4：端到端验证与离线评估

1. **自动化单测、类型校验与打包（可直接执行并实际验证）**：
   - 后端单测（含 `-Dsurefire.failIfNoSpecifiedTests=false` 避免上游模块无匹配测试失败）：
     `mvn test -pl headless/chat,chat/api,chat/server -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=AgentDataSetMapperTest,QueryPlannerTest,NL2SQLParserTest,AgentParsingFallbackTest,ChatQueryServiceImplTest,AgentServiceImplTest,ChatContextRepositoryImplTest`
   - 后端打包：
     `mvn package -pl headless/chat,chat/api,chat/server -am -DskipTests -Dspotless.skip=true`
   - Chat SDK 单测：
     `cd webapp/packages/chat-sdk && CI=true npm test -- --watchAll=false DecompositionResults.test.tsx`
   - Supersonic FE TypeScript 校验与生产构建：
     `cd webapp/packages/supersonic-fe && npm run tsc && npm run build`
2. **真实模型集成测试清单（按拦截 / 旁路分场景验证）**：
   - **纯闲聊 / 问候（`intercept=true`，且启用多轮改写并有历史 SQL）** → Step 1 短路返回 Agent 简介，**0 次 Schema 召回、0 次多轮改写调用**；
   - **闲聊旁路（`intercept=false`）** → Step 1 不召回、日志记录 `detectedBizStatus=NON_DATA_QUERY, intercepted=false`、`ChatParseResp.bizStatus=NONE`，不持久化拒答、不渲染拒答卡片，正常交由下游普通 NL2SQL 路径处理；
   - **完全超范围（`intercept=true` vs `intercept=false`）** → `intercept=true` 时短路返回数据范围简介；`intercept=false` 时不写拒答 `bizStatus`、不持久化拒答，且真实无匹配时下游 `parseAgent` 返回 `FAILED` 不重复路由、不强行编造 SQL；
   - **不确定回退（召回失败 / 低分 `UNCERTAIN`）** → 标 `NEED_CLARIFICATION` 回退普通解析，确认下游不会覆盖为 `OUT_OF_SCOPE` 拒答；
   - **单数据集简单 / 多指标（含多候选召回的简单问题）** → 经必要性检查走 `SINGLE_STEP` 快路径直通单条 SQL，页面不展示拆解卡片；
   - **单数据集多步 / 单数据集部分超范围** → 均能正确拆解展示（单数据集部分超范围展示 1 张完成卡片 + 1 张超范围卡片）；
   - **多轮省略追问**（上轮查营收，本轮问“按部门呢？”）→ Step 1 判 `UNCERTAIN` → 触发多轮改写 → 原文审计不被污染、下游映射/示例/SQL 使用改写文本；
   - **多数据集独立问题 & 依赖型问题（`{{slot}}`）** → 仅开启 `QUERY_PLANNER` 时子问题路由与执行完全正常；筛选条件冲突时终态 `FAILED` 不静默回退。
3. **离线评估与量化门槛**（`evaluation/model_eval/`）：
   - 同步更新 `evaluation/model_eval/` 与 `.github/skills/` 文档中的配置 Key 说明；
   - 验收量化指标门槛：
     - **正常数据查询误拦率**（False Rejection Rate）：`<= 1%`（目标 `0%`）；
     - **漏拆率**（多数据集/单数据集多步/部分超范围未拆解）：`<= 5%`；
     - **误拆率**（单数据集单 SQL 问题被误拆）：`<= 5%`；
     - **原子需求覆盖率**：`>= 95%`；
     - **延迟与召回约束**：`intercept=true` 闲聊快路径 Schema 召回次数 `= 0`；常规数据查询规划阶段额外延迟 `P50 <= 1.5s`、`P95 <= 3.5s`。

---

## 兼容性边界与分层回滚策略

| 风险点                                                | 影响范围与缓解 / 回滚措施                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| :---------------------------------------------------- | :------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 老 Agent 存量数据库配置兼容                           | 严格保留 `INTENT_ANALYSIS` / `QUERY_DECOMPOSE_NECESSITY` / `QUERY_DECOMPOSE` 读路径与版本表 `s2_chat_app_config` 兼容；未开启 `QUERY_PLANNER` 的老 Agent 继续由旧 Key 驱动，零迁移。                                                                                                                                                                                                                                                                                                  |
| **Phase 1B 共享内核修复对老 Agent 的影响**            | **明确声明**：Phase 1B 的 4 项缺陷修复（旁路 `intercept=false` 不再写拒答 `bizStatus`、Step 1 先于改写且原文不可变、`NONE_CONFIGURED` 不越权放行全库、`planUncertain` 不被下游覆盖为 `OUT_OF_SCOPE`）作用于共享 `QueryPlanner` 内核，**对开启了旧 `INTENT_ANALYSIS` / `QUERY_DECOMPOSE` 的老 Agent 同样生效**。因此：关闭 `QUERY_PLANNER` 仅回退新配置编排；若需连同老 Agent 一并回退 Phase 1B 行为至 `693d35fb7`，需回滚 Phase 1B 代码发布版本（独立于 Phase 1A 提交便于精确回滚）。 |
| 多需求逐项召回延迟                                    | 仅在 `requirements.size() > 1` 时逐项召回；仅单需求且文本/范围完全一致时复用改写快照，避免多需求误复用整句快照；后续延迟敏感时可针对每需求召回加有界并行（透传 MDC `traceId`）。                                                                                                                                                                                                                                                                                                      |
| `AgentDataSetMapper` 在新配置下子问题或路由找不到模型 | 在 `headless/chat` 层统一 `resolveRoutingApp`（`QUERY_PLANNER` → `QUERY_DECOMPOSE`），覆盖 `preserveDataSetCandidates`、`decompositionChild` 与普通路由三条路径并补齐单测。                                                                                                                                                                                                                                                                                                           |
| 新配置灰度回滚                                        | `QUERY_PLANNER` 默认关闭；若新配置出现异常，在 Agent 配置页关闭 `QUERY_PLANNER`（或回滚对应 `ChatAppConfig` 激活版本）即可秒级切回旧 Key 路径。                                                                                                                                                                                                                                                                                                                                       |

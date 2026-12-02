---  
name: intent-recognition-coverage  
description: 为 SuperSonic 数据查询 Agent 新增前置意图识别与需求级覆盖判断。用于区分非数据查询、识别原子需求、按需求判定数据集覆盖三态（支持/不支持/不确定）、生成拒答与简介响应；复用现有 QUERY_DECOMPOSE 拆解与 REWRITE_MULTI_TURN 改写，不新建独立重写节点，不实现跨数据集 JOIN 或结果聚合。  
---  
  
# 意图识别与需求覆盖判断  
  
## 目标与边界  
  
### 目标  
  
在 `NL2SQLParser` 解析链路前置一个**意图与需求分析**节点（新 ChatApp 场景 `INTENT_ANALYSIS`，默认关闭）：  
  
1. **意图分类**：判断（经多轮改写补全后的）用户输入是否为数据查询；非数据查询返回 `NON_DATA_QUERY` 拒答 + Agent 自我简介；  
2. **需求识别**：将数据查询拆解为原子需求清单（`requirements`），每项携带原文连续子串 `source` 作为防编造锚点；  
3. **覆盖判断**：结合召回候选对每项需求判定 `SUPPORTED / UNSUPPORTED / UNCERTAIN`；全部不支持返回 `OUT_OF_SCOPE` 拒答 + 数据范围简介；含不确定项走原路径并带警告；  
4. **衔接现有链路**：可执行子问题仍由 `QUERY_DECOMPOSE` 生成，本节点不产出最终子问题。  
  
### 明确不做  
  
- **不做独立"问题重写节点"**：`rewriteMultiTurn` + `QUERY_DECOMPOSE` 已覆盖重写能力，本节点只做意图分类与需求分析，避免重复 LLM 调用和语义漂移；  
- **不按数据集数量决定拆解**：拆解与否由 `checkDecomposeNecessity` 按"一次查询能否覆盖全部要求"判断；多个候选可能是替代选项，单数据集也可能需多步；  
- **不做跨数据集 JOIN/聚合**：需要关联计算的需求标记 `UNSUPPORTED(执行能力)`，不得因数据集均相关就宣称可执行；  
- **不改变默认行为**：功能默认关闭，未启用、LLM 禁用、显式指定 dataSetId/selectedParse、decompositionChild 请求走原路径。  
  
### 成功判据  
  
- 非数据查询被识别并返回可区分的业务状态与简介，不展示为"意图解析失败"系统错误；  
- 每项原子需求有明确覆盖状态与依据；`UNCERTAIN` 不被当作 `SUPPORTED`，也不被直接拒答；  
- 意图分析失败、模型配置缺失、输出非法时全部可观测并回退原路径，不阻断解析、不调用预设模型端点。  
  
## 实现前核对  
  
1. 阅读 `chat/server/.../parser/NL2SQLParser.java` 的 `parse()`/`parseAgent()`（254/275 行）、`tryDecompose`（442 行起）、`decomposeSkipReason`（678 行起）、`rewriteMultiTurn`（387 行起）、`checkDecomposeNecessity`（585 行起）。插入点位于 `parse()` 的 agent 分支（254 行），先于 `parseAgent`；但 `rewriteMultiTurn` 分别在 `parseAgent`（345 行）与 `tryDecompose`（471 行）两处被调用——追问必须先补全上下文再判意图，因此 `tryIntentAnalysis` 内部先调用 `rewriteMultiTurn`（复用现有方法），并在 `ParseContext` 新增 `skipRewriteMultiTurn` 标志，两处既有调用点检查该标志，避免重复模型调用与语义漂移；不能无条件继承历史条件。  
2. 阅读 `headless/chat/.../mapper/AgentDataSetMapper.java`：Prompt 层与代码层均已去除多数据集强制 top-1 伪造兜底（仅单数据集召回异常或开启紧急回滚开关 `s2.mapper.agent.top1-fallback.enable=true` 时允许代码级回退）；真实无匹配（`[]` 或全部候选 `<= 20`）统一置 `noMatchingDataSet=true` 并清空/阻断同链路非 Agent Mapper 污染，经 `ParseResp`/`MapResp` 透传至 `NL2SQLParser`。**"有候选"≠"有支持"**：兜底/低分候选归入 `UNCERTAIN`；候选为空也≠数据不存在（召回可能失败，仍归 `UNCERTAIN`）。
3. 核对 `Agent.getDataSetIds()` 空集合语义——可能表示"全部数据集"，必须先解析为当前请求和用户实际可用的范围，再用于覆盖校验和简介生成；简介不得暴露无权限的数据集、字段或样例。  
4. 核对 `ChatParseResp`（`chat/api/.../ChatParseResp.java`：15-28 行）、`ChatQueryServiceImpl.parseAndExecute` 空候选 FAILED 分支（413-427 行，即短路模板）、`QueryState` 枚举（`headless/api/.../QueryState.java` 已有 `INVALID`，**复用、不新增枚举值**）、前端 `ChatItem/index.tsx` 解析失败判断（312-321 行）与 `ParseTip.tsx`——拒答若复用 FAILED 会被前端展示成系统错误，需要独立 `bizStatus` 通道；短路逻辑置于现有 FAILED 分支之前，返回 `QueryState.INVALID` + `bizStatus` + 简介。
5. **`INTENT_ANALYSIS` 启用判断独立于 `QUERY_DECOMPOSE`**：`decomposeSkipReason` 的末尾"app 未启用"分支是针对 `QUERY_DECOMPOSE` 的，不可整体复用；应在 `parse()` 入口单独读 `chatAppConfig.get(APP_KEY_INTENT_ANALYSIS)` 判断启用，再叠加 agent/LLM/子请求/显式指定等前置条件，否则"仅开启意图分析而未开启拆解"的 Agent 无法生效。  
6. 模型安全闸门与 `multi-dataset-query-decomposition` Skill 一致：`chatModelConfig` 为 null 或 provider/baseUrl 不完整时不得调用 `ModelProvider.getChatModel`（会静默回退 `DEMO_CHAT_MODEL` 预设端点），记录原因并回退。  
  
## 推荐流程  
  
```text  
请求 -> 意图节点内部先走 REWRITE_MULTI_TURN（已有，仅当 skipRewriteMultiTurn=false，追问补全）  
  -> INTENT_ANALYSIS（新增）：意图分类 + 原子需求提取（source 锚定原文）  
  -> 非数据查询 -> bizStatus=NON_DATA_QUERY + agentIntro，直接返回  
  -> 数据查询 -> 数据集召回（已有 AgentDataSetMapper）  
  -> 逐需求覆盖判定：SUPPORTED / UNSUPPORTED / UNCERTAIN  
  -> 全部 UNSUPPORTED -> bizStatus=OUT_OF_SCOPE + dataScopeIntro  
  -> 含 UNCERTAIN -> 原路径 + decompositionWarning（可请求澄清）  
  -> 全部 SUPPORTED -> QUERY_DECOMPOSE_NECESSITY -> QUERY_DECOMPOSE / 普通解析  
```  
  
### 1. 意图与需求分析  
  
- 注册 `APP_KEY_INTENT_ANALYSIS = "INTENT_ANALYSIS"`，在 `NL2SQLParser` 构造函数中 `ChatAppManager.register` 默认 `enable(false)`，与 `APP_KEY_DECOMPOSE_NECESSITY` 同模式（114-125 行）；老 Agent 缺 key 时 `chatAppConfig.get(...)` 返回 null，保持关闭。  
- Prompt 输出结构化 JSON：`{"intent": "DATA_QUERY|NON_DATA_QUERY|UNCERTAIN", "requirements": [{"id","source","description"}], "reason"}`；`source` 必须为原文非重复连续子串。  
- 跳过判断：`INTENT_ANALYSIS` 场景未启用、agent 未启用、LLM 禁用、`decompositionChild`、显式 `dataSetId`、`selectedParse` 时走原路径，**不得调用模型**；模型输出非法、超时、异常一律按 `UNCERTAIN` 处理并记录，不得当作安全的拒答或通过。  
- 调用顺序：`tryIntentAnalysis` 内部先执行 `rewriteMultiTurn`，成功后置 `ParseContext.skipRewriteMultiTurn=true`，防 `parseAgent`/`tryDecompose` 内重复改写。
- `source` 锚点只能防编造，**不能证明需求完整**；追问补全、共享时间条件、重复措辞难以准确表示，校验时不得把 source 命中当作覆盖完整证据。  
  
### 2. 需求级覆盖判断（三态）  
  
- 对每项 requirement 独立判定，结果写入 `ParseContext.requirementCoverages`；分数档位：候选最高分 ≥60 → `SUPPORTED`；最高分 ≤19 且存在非兜底候选 → `UNSUPPORTED`（"无明确匹配依据"）；20–59 或仅兜底候选 → `UNCERTAIN`；需跨数据集 JOIN/计算 → `UNSUPPORTED(执行能力)`。
  - **候选为空的"空态"按召回是否失败拆分为两种，而不是一律 `UNCERTAIN`**：`AgentDataSetMapper.matchDataSets` 新增标志 `dataSetRecallFailed`（经 `ChatQueryContext` → `MapResp` 透传到 `NL2SQLParser.judgeCoverage`），用于区分 `[]`（真实无匹配）与召回失败：
    - LLM 明确返回 `[]`（数组初始即为空）→ `recallFailed=false` → 该项判 `UNSUPPORTED`（"数据集召回无任何匹配结果，判定为数据范围外"），使"完全没有匹配数据集"（如"杭州的出租车有多少"）能走 `OUT_OF_SCOPE` 拦截，不再落到代码级 top-1 兜底生成假答案；
    - LLM 空白响应 / 输出非法 / 数组非空但全部候选无法解析 / 异常 → `recallFailed=true` → 该项判 `UNCERTAIN`（"数据集召回失败（无候选），无法确认覆盖"，召回失败 ≠ 数据不存在），走原路径 + 警告，不直接拒答。
  - `SUPPORTED`：有明确候选及字段、指标、时间、筛选依据；  
  - `UNSUPPORTED`：真实无匹配、或以已检查授权范围内的证据确认无法满足；需跨数据集 JOIN/计算的需求单独标记为执行能力不支持；
  - `UNCERTAIN`：fallback 候选、低分候选、召回失败致候选为空、元数据不足、模型失败或歧义。
- 全部 `UNSUPPORTED` 才拒答；部分支持时区分"可回答部分"与"无法确认/不支持部分"，不得静默丢弃需求。  
- **全路径的无匹配数据集守卫**：无论 `INTENT_ANALYSIS`/`QUERY_DECOMPOSE` 是否启用，只要 `AgentDataSetMapper` 确认真实无匹配（`noMatchingDataSet=true` 且 `!dataSetRecallFailed`），`tryDecompose` 与 `parseAgent` 均将其分流至 `OUT_OF_SCOPE` 拒答通道（填 `agentIntro`/`dataScopeIntro`/`errorMsg`、清拆解警告、跳过 `MapModeEnum.ALL` 重试），受 `shouldRejectNoMatchingDataset` 控制（优先读 per-agent `INTENT_ANALYSIS`/`QUERY_DECOMPOSE` 的显式 `intercept`，未配置时读 `s2.parser.no-match-dataset.reject.enable`，默认 `true`）；仅当当前 `bizStatus` 为 `NONE`/`NEED_CLARIFICATION` 时覆盖，对已有 `PARTIAL` 不覆盖且不短路返回 `true`。
- `ErrorMsgRewriteProcessor.accept` 增加守卫：`bizStatus` 为 `NON_DATA_QUERY` 或 `OUT_OF_SCOPE` 时返回 `false`（不再用 LLM 改写拒答类错误），避免把中文"无匹配数据集"改写成误导性的英文引导语。
- 将 `SUPPORTED` 需求清单注入 `QUERY_DECOMPOSE` prompt 作为覆盖校验清单，检查拆解结果是否遗漏需求；不要在本节点和拆解节点各自独立生成最终子问题。  
  
### 3. 响应契约与前端  
  
- `ChatParseResp` 新增：`bizStatus`（`NONE/NON_DATA_QUERY/OUT_OF_SCOPE/PARTIAL/NEED_CLARIFICATION`）、`agentIntro`、`dataScopeIntro`、`requirementCoverages`；`QueryResult` 透传同名字段；旧客户端与关闭功能的请求契约不变。  
- `parseAndExecute`（413 行起）：在现有空候选 FAILED 分支（414-427 行）**之前**检查 `bizStatus`，拒答类直接返回 `QueryState.INVALID` + 简介的 `QueryResult`，不进入解析失败分支；状态需写入历史记录。  
- 数据范围简介 `dataScopeIntro` 的每项以"数据集名[：描述]"呈现：`buildDataScopeIntro` 通过 `DataSetService.getDataSet(dataSetId)` 拉取 agent 绑定数据集的元数据，名称 + 描述拼接；无描述只显示名称；元数据不可用时回退 `数据集 <id>` 占位。沿用 agent 绑定语义（不额外做用户过滤——agent 已绑定可见范围）。
- 前端 `ChatItem`：解析失败判断（312-321 行）之前检查 `bizStatus`；`NON_DATA_QUERY`/`OUT_OF_SCOPE` 渲染简介卡片（非错误样式），`PARTIAL`/`NEED_CLARIFICATION` 复用 `decompositionWarning` Alert；`ParseTip` 对拒答状态不显示"意图解析失败"。  
  
### 3.1 拦截开关（per-agent，全局兜底）  
  
拦截是否为可调参数：`isIntentIntercept(intentApp)` 以 **agent 优先、全局兜底** 解析——  
  
- 该 agent 的 `INTENT_ANALYSIS` ChatApp 显式设置了 `intercept`（数据库 `s2_chat_app_config.intercept` 非空，来自 `ChatAppVersionDraft.intercept` / `ChatApp.intercept`）时，直接采用 agent 值（true=拦截 / false=放行）；  
- 未显式设置（null/老 agent）时，回退到全局参数 `s2.parser.intent-analysis.intercept`（`ParserConfig.INTENT_ANALYSIS_INTERCEPT`，默认 false=旁路）；  
- 两者都无法解析时保守放行（false）。  
  
这样：老 agent 行为不变（回退全局）；运维可将全局当"默认值/灰度总闸"，而业务方可按 agent 灵活覆盖。`ChatAppConfigServiceImpl.saveDraft` 持久化 `intercept` 并纳入 `isSameContent` 内容比较；`AgentServiceImpl.convert` 从激活版本映射到 `ChatApp.intercept`。  
  
### 4. 落地顺序  
  
1. **旁路观测**：意图分析与覆盖判断只记录 `keyPipelineLog`，与原流程结果对照，不拦截；  
2. **接入拒答通道**：bizStatus 贯通后端 → 前端 → 历史记录；  
3. **覆盖清单注入拆解 prompt**，校验需求覆盖率；  
4. **灰度启用拦截**：用预先标注的案例评估非查询误拦率、候选缺失率、需求覆盖率、延迟与成本后逐步放开。单数据集多步（`allowedDataSetIds.size() < 2` 跳过，464-468 行）暂不放开，列为后续项。  
  
## 验证与交付  
  
```bash  
mvn test -pl chat/server -Dtest=NL2SQLParserTest,ChatQueryServiceImplTest  
git diff --check  
```  
  
至少覆盖：  
  
1. 默认关闭、旧 Agent 缺 key、LLM 禁用、显式指定数据集/已选解析、decompositionChild，均无额外模型调用且行为不变；`skipRewriteMultiTurn` 置位后 `parseAgent`（345 行）与 `tryDecompose`（471 行）不再重复改写；  
2. 意图输出：DATA_QUERY / NON_DATA_QUERY / UNCERTAIN、非法 JSON、空 requirements、source 非原文子串；  
3. 覆盖判定：兜底候选、低分候选、无明确匹配依据（≤19 分）、候选为空、部分支持、需 JOIN 的需求、越权数据集 ID;
4. 拒答分支：bizStatus 序列化、parseAndExecute 短路、历史记录、前端简介卡片与 ParseTip 不显示解析失败；  
5. 追问场景：先经 rewriteMultiTurn 再判意图，不无条件继承历史条件。  
  
Mock 测试只能证明分支行为，不能证明模型识别质量；真实模型评估参照 `decomposition-necessity-evaluation` Skill 的标注与计量方法，分别统计非查询误拦率、需求召回覆盖率和最终问题覆盖率。完成后说明实现边界、配置开启方式、兼容性及未验证项。

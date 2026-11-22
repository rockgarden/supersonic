````markdown
---
name: multi-dataset-query-decomposition
description: 优化或实现 SuperSonic 的独立问题拆解重写与多数据集语义解析。用于处理收敛前候选保留、子问题上下文隔离、解析结果分组、兼容回退和端到端验证；不复用或覆盖现有 REWRITE_MULTI_TURN；不把多个候选 SQL 等同于跨数据集联合执行。
---

# 多数据集问题拆解与解析

## 目标与边界

### 目标

为显式启用 `QUERY_DECOMPOSE` 场景的 Agent，在 LLM 语义解析前增加"问题拆解重写"节点：

1. **单数据集问题**：将用户自然语言问题重写为包含标准语义信息（明确时间范围、标准指标/维度名）的问题，再交给语义 SQL 解析；
2. **多数据集问题**：将问题拆解为多个子问题，每个子问题绑定一个 dataSetId 且语义自包含，分别走现有单数据集解析链路生成 S2SQL 候选；
3. **依赖型子问题**：解析阶段不执行，附加为 `pendingSubQuestions` 挂载到上游候选，由执行层在上游结果返回后回填并发起二次解析。

`QUERY_DECOMPOSE` 是独立于 `REWRITE_MULTI_TURN` 的新场景：

- `REWRITE_MULTI_TURN` 只负责利用上一轮成功查询改写多轮问题，保留其现有行为和默认关闭状态；
- 不复用该节点的 prompt、文本覆盖逻辑或请求副作用；
- 如需同时启用多轮改写，先在独立副本上执行 `REWRITE_MULTI_TURN`，再执行拆解；不得修改原始审计文本；
- 上游拆解失败时，仍可回退到多轮改写后的原问题解析，或直接回退到现有解析链路。

### 交付物

- 每个子问题产出独立的 `SemanticParseInfo` 候选，携带子问题 ID、重写文本、dataSetId 及与原问题的关联，进入 `candidateQueries`/`selectedParses`；
- 响应以**分组结构**返回：按子问题分组的候选列表 + 每组成功/失败状态；原问题保留用于展示与审计；
- 并行子问题支持按组 top-1 并行执行，聚合返回 `List<QueryResult>`；依赖子问题通过 `relatedResults` 携带二次查询结果。

### 明确不做

- **不做跨数据集 JOIN**：每个子问题生成独立 S2SQL，不合并为单条 SQL；
- **不做结果聚合/对比计算**：多条查询结果并列返回，不做维度对齐、指标合并或结论生成；
- **不改变默认行为**：功能默认关闭，未启用、LLM 禁用、用户显式限定单数据集或已选解析时，走原有 `HeuristicDataSetResolver` 单选路径，行为与现状完全一致。

### 成功判据

- 多数据集问题的每个子问题都能在其 dataSetId 下产出可翻译、可执行的解析候选；
- 任一子问题失败不影响其他子问题，且部分失败不被标记为完整成功；
- 拆解失败、模型配置缺失、候选不足等异常路径全部可观测并回退原路径，不阻断解析、不调用预设模型端点。

### 边界声明

不得将互相补充的子问题伪装成可互换的候选答案，也不得声称用户已获得完整对比结果。如果任务明确要求联合执行或对比回答，需另行设计多查询执行、维度与时间口径对齐、合并规则、权限、结果展示和部分失败处理；单靠本 Skill 的解析流程不足以满足该要求。

### 实施阶段

- 第一阶段实现拆解、分组解析、按组 top-N、模型安全回退和兼容旧响应；
- 第二阶段实现无依赖子问题的并行执行、多结果持久化和前端分组展示；
- 第三阶段再实现依赖回填、slot 提取和递归深度控制；
- 未完成第二阶段时不得声称支持多数据集并行执行；未完成第三阶段时不得声称支持依赖型子问题。

## 实现前核对

1. 从 `chat/server/.../parser/NL2SQLParser.java`、`util/QueryReqConverter.java` 到 `headless/server/.../facade/service/impl/S2ChatLayerService.java` 和 `utils/ChatWorkflowEngine.java`，确认实际 Agent 请求、schema、映射、解析和响应链路。注意 `NL2SQLParser.parse` 本身已按数据集循环调用 headless parse（STRICT→MODERATE→LOOSE 降级，每数据集取 top-1 进 candidateParses），但循环对象是 `queryNLReq.getDataSetIds()`（请求/Agent 限定的数据集），不是 `mapInfo` 命中集——该机制不能替代拆解节点的候选判断。
2. 检查 `headless/chat/.../mapper/AgentDataSetMapper.java`：多候选时 `refineBestDataset` 收敛到唯一数据集写入 `agentSelectedDataSetIds`，`boostBestDataset` 给最佳数据集匹配项 similarity +0.15；`HeuristicDataSetResolver` 取 `agentSelectedDataSetIds.iterator().next()` 完成单选。检查 `ChatQueryContext` 构造函数：`request.getSelectedParseInfo()` 会预填 `mapInfo` 和 `similarDataSets`，已选解析路径绕过正常映射。仅在 `LLMSqlParser` 的 `getDataSetId` 前插入节点无法保证拿到多候选。
3. 检查 `LLMRequestService`、`LLMResponseService`、时间解析及语义/物理 SQL 纠错器，确认原问题和子问题分别在哪里使用。检查解析排序、持久化和执行入口，尤其是 `SemanticParseInfo.sort`、`batchSaveParseInfo` 与只执行 `selectedParses.get(0)` 的调用（`parseAndExecute`、`ChatQueryController.query`）。
4. 检查应用配置的默认值、旧 Agent 反序列化、前端表单保存、模型配置注入以及 `ModelProvider` 的回退行为（`DEMO_CHAT_MODEL` 预设端点）。注意 `ChatApp.chatModelConfig` 是 `@JsonIgnore` 字段——需确认 agent 的 `chatAppConfig` 在每次请求时是否重新填充该字段（若从 DB 反序列化恢复则为 null）。不要从 `headless-chat` 直接依赖反向依赖它的 `headless-server`。

## 推荐流程

```text
请求与用户显式选择
  -> 确定可用、获授权的数据集范围
  -> 显式启用拆解且允许多数据集时，保留映射阶段收敛前的候选和匹配信息
  -> 拆解服务：原问题 + 受限候选摘要 -> 结构化子问题
  -> 严格校验整份拆解结果
  -> 为每个子问题建立独立上下文 -> 生成、纠错、翻译
  -> 以分组结果和明确状态返回；原问题继续用于展示与审计
```
````

未启用、LLM 被禁用、用户显式限定单数据集或明确选择既有解析时，应保留原路径。候选数不大于一时可以跳过拆解，但只能说明**候选不足**，不能证明原问题实际只涉及一个数据集。区分用户主动选择与系统自动选择：不能让系统选出的单条解析提前阻断启用拆解的路径，也不能忽略用户明确选择。

### 1. 候选来源和兼容回退

- 在 `AgentDataSetMapper.doMap()` 执行 `refineBestDataset` 收敛前保存候选快照；不得等收敛后再从被删除的 `mapInfo` 中猜测候选。
- 快照至少保留收敛前的数据集 ID、名称、匹配项、候选分数和可用于拆解的受限或完整 `DataSetSchema`。保留原始最佳数据集和原有 resolver 语义，用于拆解未启动或失败时回退；关闭功能时行为不变。
- 候选必须同时满足请求数据集约束、Agent 范围、当前用户授权和可用的 `DataSetSchema`；核实空集合在现有接口中的含义，不能将"空"错误解释成无限制。模型输出再次按同一白名单校验。
- `similarDataSets` 是相似数据集展示字段，不是拆解候选白名单；`agentSelectedDataSetIds` 是收敛后系统选择，不代表用户选择；系统自动选择不得提前阻断拆解，用户主动选择或 `selectedParseInfo` 必须作为边界保留。
- 对候选召回不足的情况明确标记为"候选召回不完整"，不能把候选不足解释成原问题只涉及一个数据集。
- 为已选解析（`selectedParseInfo` 预填）、系统自动选择（`agentSelectedDataSetIds`）、映射为空和映射仅命中部分数据集的路径分别设计并测试。候选召回可能不完整时，应明确这一限制，不能仅凭 ID 合法就宣称拆解完整。

### 2. 配置和模型

- 注册独立的 `QUERY_DECOMPOSE` 场景，**默认关闭**（`enable(false)`，与 `NL2SQLParser` 中 `APP_KEY_MULTI_TURN` 的注册惯例一致）；老 Agent 缺少该 key 时仍关闭，打开表单或保存不得隐式启用。配置更新和生效应遵循现有版本管理方式。
- 使用 `chatApp.getChatModelConfig()` 获取模型配置——该 `@JsonIgnore` 字段由上游构建 `chatAppConfig` 时填充，与 `OnePassSCSqlGenStrategy` 的用法一致。`ModelConfigHelper` 位于 `headless-server` 模块，`headless/chat` 不可依赖。
- `chatModelConfig` 为 null、provider/baseUrl 不完整或无法解析时，**不得**调用 `ModelProvider.getChatModel`——它会静默回退到 `DEMO_CHAT_MODEL` 预设端点（含硬编码凭据），导致用户问题被发往外部地址。此时记录原因并走约定的原路径。不要新增模型地址或凭据。
- 模型调用前至少校验 `chatModelId`、配置对象、provider、baseUrl 和 modelName；校验失败应只记录具体原因并回退，不得尝试预设端点。
- 该模型安全闸门是拆解场景的局部要求；公共 `ModelProvider` 是否长期移除 DEMO 回退应另列为单独安全修复，不要求拆解节点依赖反向模块。
- 为 prompt 和模型调用设置有界的候选摘要、输入长度、超时和可观测的失败原因；复用项目已有机制。日志遵循现有数据保护策略，不额外记录密钥或不必要的敏感信息。

### 3. 拆解与校验

- 摘要包含数据集 ID、名称、必要的指标/维度名称和有助消歧的描述或同义词；控制大小并保持稳定顺序。可提供当前日期和相关业务术语，避免引入不相干数据。
- 结构化结果至少包含子问题 ID、数据集 ID、完整重写问题；依赖型子问题增加 `dependsOn`（上游子问题下标）和 `dependencySlot`（待回填值描述），`rewrittenQuestion` 中用 `{{slot}}` 占位符标记回填位置；必要时包含不可回答原因。提示词要求保留过滤条件、时间、粒度和语言，不得自行补造字段、条件或数据集。相同数据集可以有多个不同子问题；不要按数据集 ID 直接去重或取首条。
- 校验空结果、空文本、无效或越权 ID、重复子问题以及规模上限。不要静默过滤导致缺失子问题，不要静默截断：无法保证完整性时，将拆解判为失败并记录原因，按约定回退或返回明确错误。精确重复可按稳定规则去重，不能丢弃不同语义。
- 模型超时、异常、非法输出、缺配置和未命中均需区分并可观测；测试时注入可替换的模型或提取器，不依赖真实外部模型。

### 4. 子问题解析和上下文隔离

- 保留 `LLMRequestService.getLlmReq(queryCtx, dataSetId)` 的兼容入口；为子问题提供显式文本入口（`getLlmReq` 增加 `String queryText` 参数重载），不修改共享 `request.queryText`。每个子问题的候选必须携带可追溯的子问题 ID、重写文本、数据集和原问题关联——可写入 `parseInfo.properties`（随 `batchSaveParseInfo` 持久化）。
- 为每个子问题建立独立 `QueryNLReq` 副本，不修改传入的共享 `ChatQueryContext.request` 或共享 `ChatAppConfig`。
- 重试和纠错前复制 `ChatModelConfig`；至少隔离 temperature、jsonFormat 和 jsonFormatType 等可能被重试或策略修改的字段，避免一个子问题污染另一个子问题。
- `mapInfo` 当前基于原问题：验证字段阈值裁剪、值链接和术语是否仍完整；必要时为各子问题在该数据集范围内重新映射，或使用经过限制的完整 schema。不可让其他数据集的过滤条件泄漏到当前子问题。
- 生成 SQL 后，相关时间解析、语义纠错、物理 SQL 纠错、示例记录应使用对应子问题上下文；展示和审计仍保留原问题。`LLMResponseService` 已为每个候选按 `partitionDimension` 新建 `DateConf`，但需确认纠错器不会跨候选改写共享时间对象。
- 每个子问题单独捕获和记录失败，其他子问题可继续；但不能把部分成功标为完整成功。所有子问题均无结果时不得直接 `return` 冒充成功：记录后按约定回退或报错。回退前确保不会混入已产生的部分候选。
- 修复 `LLMSqlParser` 重试链路中 `chatAppConfig.get(OnePassSCSqlGenStrategy.APP_KEY).getChatModelConfig()` 的空值处理，避免对共享 `ChatModelConfig` 做跨子问题的意外修改（如 temperature 0→0.5 的副作用会泄漏到后续子问题）；确认所选 SQL 策略的行为，而不是只针对一个 app key 判空。

### 5. 输出契约与下游

- 明确区分同一子问题内的**备选解析**与不同子问题之间的**互补关系**。采用向后兼容的分组字段或独立响应结构，包含每个子问题的 ID、文本、数据集、候选及成功/失败状态；核对 `SemanticParseInfo.sort`、parse ID、`batchSaveParseInfo` 持久化和反序列化。旧客户端及关闭功能的请求保持原契约。
- 分组响应建议提供可选字段 `subQuestionGroups` 和 `decompositionStatus`；旧客户端继续读取 `selectedParses`，新客户端读取分组结构。关闭功能时不得新增必填字段或改变原响应。
- 持久化需保存子问题归属、原问题、重写文本、候选序号和分组状态；不能继续只保存 `parseId <= 1` 的单条结果。若数据库结构不足，先增加兼容 JSON 字段，再提供主结果与分支结果的明确读取契约。
- 不让全局排序或 `PARSER_SHOW_COUNT` 展示数量限制丢失整个子问题——应按子问题分组后每组保留 top-N，而非全局 top-N。为翻译汇总状态定义确定规则：全部成功、部分成功、全部失败；不要由最后一个候选的处理结果覆盖整体状态（`performTranslating` 逐候选累积 errorMsg 的模式需扩展为分组状态）。
- 检查 `parseAndExecute`、REST 入口及前端消费：默认只执行 `selectedParses.get(0)` 的入口不能宣称支持联合回答；`saveQueryResult` 只保存 `parseId <= 1` 的结果，多结果持久化需同步调整。若当前客户端无法正确展示分组，显式提示不支持或回退兼容路径，不返回看似完整的结果。
- 并行（无依赖）子问题的多结果执行：对 `selectedParses` 按子问题/dataSetId 分组取每组 top-1，用 `CompletableFuture` 并行调用 `execute(parseId)`（可参考 `parseAndExecuteEncapsulation` 的线程池模式，上限有界），聚合为 `List<QueryResult>` 或分组结构一次返回；不得要求前端循环 `queryData` 逐条触发作为默认路径。任一子查询失败只标记该分支状态，不影响其他分支返回。
- 并行执行与依赖执行共存时，先并行执行所有无依赖子问题，再按 `pendingSubQuestions` 编排依赖分支；两类结果在响应中可区分来源。
- 依赖型子问题（`dependsOn` 非空）不在解析阶段执行：序列化挂载到其依赖子问题对应 dataSetId 候选的 `parseInfo.properties["pendingSubQuestions"]`；上游无候选时丢弃并记日志。
- 执行层在 `ChatQueryServiceImpl.parseAndExecute` 中编排：改为带 depth 参数的递归实现（上限建议 2，防循环依赖）；执行 top-1 候选后读取 `pendingSubQuestions`，从 `QueryResult` 提取 slot 值（默认第一行第一列，或按 `dependencySlot` 列名匹配，多行取首行并记日志），替换 `rewrittenQuestion` 中 `{{slot}}` 占位符，构造同 `chatId`/`agentId` 的新 `ChatParseReq` 递归调用；第二轮请求须禁用 `QUERY_DECOMPOSE` 防止再次拆解。slot 值为空时跳过该子问题，主结果正常返回。
- 依赖结果通过 `QueryResult` 新增的 `relatedResults` 字段（或追加 `textSummary`）合并返回；明确该字段的序列化与前端展示契约，旧客户端不受影响。

## 验证与交付

按实际改动选择最小相关测试，再运行模块编译；根目录命令可从 `mvn test -pl headless/chat -am` 和 `mvn package -pl headless/chat -am -DskipTests -Dspotless.skip=true` 起步，若修改其他模块则包含相应模块。前端有改动时运行仓库已有的相关测试或构建命令。报告准确命令与结果，不将 mock 测试称为真实模型端到端测试。

至少覆盖：

1. 默认关闭、旧 Agent 缺 key、开启后保存重载、LLM 禁用、单数据集和用户显式选择，均符合预期且关闭路径无额外模型调用。
2. 从实际 Agent 入口覆盖 `AgentDataSetMapper` 收敛（`refineBestDataset` + `boostBestDataset`）和 `selectedParseInfo` 预填路径，验证两个数据集均到达拆解；测试受限、未授权、schema 缺失及候选召回不足。
3. 拆解有效、空值、越权或无效 ID、重复项、相同数据集不同子问题、超限、超时、模型配置缺失；验证没有静默丢项或调用 `DEMO_CHAT_MODEL` 预设端点。
4. 原问题不被修改，子问题字段/值/时间和纠错上下文隔离；不同数据集的 `DateConf` 互不覆盖。可参考 `headless/chat/src/test/java/com/tencent/supersonic/headless/chat/s2sql/LLMRequestServiceTest.java`，先确认其与当前实现是否一致，不修改用户已有测试以掩盖问题。
5. 子问题全部失败、部分失败、翻译成功与失败顺序变化；验证状态、错误、分组、排序和持久化，不将部分结果表示为完整答案。
6. 端到端模拟"对比各产品销售额和库存周转率"，验证两组对应数据集的解析均可返回；并行子问题验证按组 top-1 并行执行与 `List<QueryResult>` 聚合返回、单分支失败隔离；依赖型场景（"销售额最高的产品的库存周转率"）验证 `pendingSubQuestions` 挂载、slot 回填、二次解析和 depth 上限；若还要求完整对比，另测两条查询执行及结果对齐，不能以两条候选 SQL 代替。

完成后说明实现边界、配置开启方式、兼容性、测试结果及任何未验证的外部模型或 UI 场景。

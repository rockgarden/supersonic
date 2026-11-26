---
name: input-suggestion-dataset-binding
description: 实现 SuperSonic "启用输入联想后不影响多数据集拆解，且前端输入联想可一次绑定多个数据集"。用于：前端把多个联想推荐项的数据集聚合为 dataSetIds 集合随 parse 请求下发；后端 QueryReqConverter / decomposeSkipReason 把"多数据集绑定"视为候选范围（允许拆解）、仅"单数据集显式绑定"仍跳过拆解；同步前端类型、日志与测试。不把 searchRecommend 检索结果当作解析候选，不做跨数据集 JOIN/结果聚合。
---

# 输入联想多数据集绑定与多数据集拆解（实施方案）

## 目标与边界

### 目标行为（本 Skill 执行后应达成的效果）

1. **启用"助理管理-基本信息-输入联想"后，不再阻断多数据集拆解**：用户在输入联想中可一次勾选/绑定**多个数据集**，随 `/chat/query/parse` 请求下发为 `dataSetIds` 集合；后端把该集合视为**允许拆解的候选范围**，继续走 `QUERY_DECOMPOSE`；
2. **单数据集显式绑定仍跳过拆解**：仅用户明确固定到**单个**数据集时，`dataSetId`（单值）非空 → `decomposeSkipReason` 保持返回 `"request specifies a dataset"`，行为与现有一致；
3. **兼容既有请求**：未启用联想、`enableSearch=false` 或未命中时沿用原有解析；旧客户端传入有效单值 `dataSetId` 的锁定语义不变。启用联想但未主动绑定时不再从匹配项隐式带入 `dataSetId`；绑定与 agent 限定完全不相交时明确拒绝请求。这两处是有意的行为变化。

### 核心设计取舍

当前链路把"联想命中"与"主动绑定"混为一个单值 `dataSetId`。本实施方案引入**多值绑定**：

- `ChatParseReq` 新增 `dataSetIds: Set<Long>`（多值），保留既有 `dataSetId: Long`（单值）；
- 前端仅当用户**主动勾选数据集**时才填充绑定字段；联想仅命中或仅选用推荐文本时不带任何数据集字段；
- 后端判定规则：
  - `dataSetId`（单值）非空 → **跳过拆解**（显式锁定单数据集，维持现状）；
  - 仅 `dataSetIds` 非空 → 不因显式单值而跳过，作为候选白名单继续经过其他拆解关卡；有效集合不足两个时仍会回退。

### 明确不做

- **不把 searchRecommend 检索结果当作解析候选**：推荐项 = 数据集绑定入口，不等于 `selectedParses`/`candidateParses`/可执行 SQL；
- **不做跨数据集 JOIN / 结果聚合 / 对比结论生成**：拆解与合并逻辑仍由 `multi-dataset-query-decomposition` Skill 与执行层负责；
- **不修改单数据集跳过语义**：`decomposeSkipReason` 对单值 `dataSetId` 的跳过规则保持不变。

## 代码事实与证据链

以下为已核实路径（改动前先核对行号，因后续合并可能漂移）：

### 1. 推荐项数据结构

- 后端检索返回 `SearchResult`（`headless/api/.../pojo/response/SearchResult.java`）：`recommend`、`subRecommend`、`dataSetId`(Long 单值)、`dataSetName`、`schemaElementType`、`isComplete`。
- 前端 `SearchRecommendItem`（`webapp/packages/chat-sdk/src/common/type.ts`）只声明 `modelId/modelName/recommend/subRecommend/schemaElementType`，未声明 `dataSetId/dataSetName`；`ChatFooter` 却读取 `option.dataSetId/dataSetIds/dataSetName` —— 类型与真实响应不一致，需补齐。
- **现状缺陷**：`SearchResult` 不包含 `dataSetIds`，因此直接读取标准响应的 `option.dataSetIds` 得到 `undefined`；现有推荐接口并未提供多值绑定。一次绑定多个数据集必须由前端根据用户主动选择的多个单值 `dataSetId` 累积去重，不能把类型声明补齐误认为已实现多选。

### 2. 前端绑定与回传

- `searchRecommend(queryText, chatId, modelId, agentId)` POST `/chat/query/search`（`service/index.ts`）；后端 `ChatQueryController.search → ChatQueryServiceImpl.search`，要求 `agent.enableSearch()` 为真。
- `ChatFooter.sendMsg`（`webapp/packages/chat-sdk/src/Chat/ChatFooter/index.tsx`）：

  ```ts
  if (option && isSelect) {
    onSendMsg(option.recommend, option.dataSetIds);   // 选中推荐项
  } else {
    onSendMsg(value.trim(), option?.dataSetId);        // 直接输入但存在匹配项
  }
  ```

- `ChatFooter.onSendMsg` 第二参数在 `Chat/index.tsx.onSendMsg` 作为 `modelId` 写入消息项（`modelId: modelId === -1 ? undefined : modelId`）。当前仅支持一个 `modelId`，多值需扩展。

### 3. 数据集 ID 进入 parse 请求

- `chatParse({ ...modelId })`（`service/index.ts`）发 `dataSetId: modelId`。
- 后端 `ChatParseReq.dataSetId`（`chat/api/.../pojo/request/ChatParseReq.java`）为单个 `Long`。
- `QueryReqConverter.getDataSetIds(ParseContext)`（`chat/server/.../util/QueryReqConverter.java`）当前把单值 `requestDataSetId` 收敛为集合：

  ```java
  Long requestDataSetId = chatParseReq.getDataSetId();
  if (Objects.nonNull(requestDataSetId)) {
      if (CollectionUtils.isEmpty(dataSetIds)) return Collections.singleton(requestDataSetId);
      Set<Long> copy = new HashSet<>(dataSetIds);
      copy.removeIf(id -> !id.equals(requestDataSetId));   // 收敛为单个
      return copy;
  }
  return dataSetIds != null ? new HashSet<>(dataSetIds) : Collections.emptySet();
  ```

- `QueryNLReq.dataSetIds`（`headless/api/.../pojo/request/QueryNLReq.java`）本就是 `Set<Long>` —— 天然支持多值。

### 4. 后端跳过多数据集拆解

- `NL2SQLParser.decomposeSkipReason(ParseContext)`（`chat/server/.../parser/NL2SQLParser.java` 约 640-655 行）：

  ```java
  if (parseContext.getRequest().getDataSetId() != null) {
      return "request specifies a dataset";   // 单值 → 跳过
  }
  ```

- `tryDecompose`（约 440 行起）：`skipReason != null → return false`。其后由 `buildDecomposeQueryNLReq` 得到 `allowedDataSetIds`；约 461 行先检查**非空且 `size() < 2`**，满足时直接跳过拆解并回退原解析。然后映射并按该集合过滤候选，候选数不足 2 或超过上限时同样跳过。故请求多值经 agent 限定求交后只剩 1 个时，会在映射和拆解模型调用前回退，原解析仍须限定在该交集。
- **空集不能代表拒绝访问**：上述数量关卡不拦空集，候选过滤也把空集视为不限制；`MapFilter.filterByDataSetId` 对空集同样不做过滤。请求有绑定且与 agent 限定集合的交集为空时，必须在进入拆解或普通解析之前显式拒绝，不能返回空集后回退，否则可能扩大范围。agent 配置的空集合原有含义仍须保持；agent 限定不替代既有用户权限校验。
- 子问题解析按 `childRequest.setDataSetId(subQuestion.getDataSetId())` + `setDataSetIds(Collections.singleton(...))`（约 867-868 行）—— 子问题仍是单数据集，不影响。

## 实施方案

### A. 后端：新增多值 dataSetIds

1. `ChatParseReq` 新增字段 `private Set<Long> dataSetIds;`（默认空集合或 null）。
2. `QueryReqConverter.getDataSetIds` 使用以下规则，并确保拆解和普通解析使用相同的有效范围：
   - 优先取非空单值 `dataSetId`；否则取非空 `dataSetIds`；两者均未指定时沿用现有 agent 集合行为。agent 集合为空时保持现有“不额外按 agent 集合限定”的语义。
   - 请求有绑定且 agent 集合非空时，取请求集合与 agent 集合的交集；若交集非空，返回独立副本，既有用户权限校验仍须生效。
   - 请求有绑定、agent 集合非空且交集为空时，在任何拆解、映射或普通解析前以项目已有错误处理机制明确拒绝请求并告知用户；不得把空集合交给下游当作不限制，也不得静默回退到 agent 全量。单值和多值均遵循此规则。
3. `NL2SQLParser.decomposeSkipReason` 保留单值判断，不对多值增加跳过分支：

   ```java
   if (parseContext.getRequest().getDataSetId() != null) {
       return "request specifies a dataset";          // 单数据集显式绑定：跳过（保持现状）
   }
   // 多数据集绑定：作为候选范围，允许进入拆解
   // （无需 return，继续走 QUERY_DECOMPOSE app 是否启用等其余关卡）
   ```

   非空有效集合仅剩一个时由 `tryDecompose` 的数量关卡回退，而不是返回上述单值跳过原因；多值仅表示允许继续尝试，不保证拆解成功，还须满足配置、候选数量、必要性判定等既有条件。直接调用 API 只传 `dataSetIds=[x]` 时也走数量关卡；前端单选则按 B.3 同时发送 `dataSetId`，走既有单值跳过路径。

### B. 前端：输入联想支持多选并下发 dataSetIds

1. `Chat/models.ts`/`common/type.ts` 补齐 `SearchRecommendItem` 的 `dataSetId`(number) 与 `dataSetName`；新增消息项的 `dataSetIds?: number[]` 字段（`Chat/index.tsx` 消息对象增加该字段）。
2. `ChatFooter` 的下拉支持**按数据集多选绑定**，明确文本和绑定是两个独立操作：
   - 输入框是问题的唯一来源。用户可直接输入完整问题；选择推荐文本只替换输入框文本，不隐式绑定数据集。发送时使用输入框当前内容去除首尾空白，并沿用现有 `/助理` 前缀处理后作为 parse 的 `queryText`；不得拼接数据集名称或多个 `recommend`。
   - 每个有效推荐项提供单独的勾选操作，按其单值 `dataSetId` 加入/移除待绑定集合；勾选不替换或追加输入文本，也不立即发送。相同 ID 去重，缺少有效 ID 的推荐项不可用于绑定。允许跨现有按 `dataSetName` 分组的选项勾选，不要求推荐文本相同；组名仅用于展示，不参与发送文本或身份判定。
   - 界面展示当前已选数据集（可逐项取消和全部清除）。勾选时将集合绑定到当前问题文本和当前助理：用户修改输入文本（包括选用不同推荐文本或清空输入）或切换助理时立即清空集合，必须重新勾选；焦点变化、下拉开关或同一问题的推荐结果刷新不清空。忽略旧问题或旧助理的异步推荐结果，避免错误绑定。
   - 用户点击发送或按 Enter 时，非空问题与当前集合一起传给 `onSendMsg(msg, { dataSetIds })`（或类型安全的等价参数）；无选择则不带绑定字段。发送成功提交消息后清空待绑定集合；空白问题不发送。不能从文本匹配项自动推断绑定，也不能因某一推荐项被点击而使用其 `dataSetIds`。
   - 示例：输入“比较今年收入”，分别勾选 A、B 两组中的数据集 10、20，发送 `queryText="比较今年收入"`、`dataSetIds=[10,20]`；若之后先把问题改为“比较去年收入”，原绑定立即清空，须重新选择。
3. `service/index.ts` 的 `chatParse` 增加可选 `dataSetIds?: number[]`，请求体同时携带 `dataSetId`（单值，当集合长度为 1 时）与 `dataSetIds`（集合长度 ≥1 时）：

   ```ts
   dataSetId: dataSetIds?.length === 1 ? dataSetIds[0] : undefined,
   dataSetIds: dataSetIds && dataSetIds.length > 0 ? dataSetIds : undefined,
   ```

4. 单一明确选择：`dataSetIds = [x]` → 后端走单值路径，跳过拆解（兼容旧行为）。
5. 未勾选任何数据集 → 不发送 `dataSetId`/`dataSetIds`。启用联想且文本恰好匹配推荐项时，这有意替代原先可能隐式传入 `option.dataSetId` 的行为；未启用联想的路径不变。

### C. 类型与可观测

- 选择用 `Set<Long>` 或 `number[]` 需前后端一致；后端 `ChatParseReq` 用 `Set<Long>`，前端序列化为数组即可（JSON 数组 → 集合）。
- 后端日志在 `tryDecompose`：当 `allowedDataSetIds.size() >= 2` 且源自请求绑定而非 agent 全量时，记录 `QUERY_DECOMPOSE using bound dataSetIds={}`，便于确认拆解未被跳过。
- 单值跳过日志不变：`QUERY_DECOMPOSE skipped: request specifies a dataset`。

## 验证与交付

按最小相关测试起手，再运行受改模块编译：

- 后端：`mvn test -pl chat/server -am`；编译 `mvn package -pl chat/server -am -DskipTests -Dspotless.skip=true`。
- 前端：`cd webapp && pnpm test`（或对应包测试）；无改动模块不触碰。

至少覆盖：

1. 未启用联想 / `enableSearch=false` / 未命中：请求与现状一致；启用联想但未主动绑定，包括文本匹配推荐项时，不发送绑定字段。
2. 前端单选同时发送单值与单元素集合，后端返回 `request specifies a dataset`；直接 API 仅发送 `dataSetIds=[x]` 时不返回该原因，但由数量关卡跳过拆解并限制普通解析范围。
3. 多选 `[x,y]`：有效集合为 `[x,y]` 时通过数量关卡并仅在该范围内尝试拆解；仍须分别测试候选不足和其他既有回退条件。agent 交集只剩 `[x]` 时，拆解阶段的映射和拆解模型不调用，普通解析仅使用 `[x]`。
4. 单值和多值请求与非空 agent 集合的交集为空时，明确报错，不调用拆解、映射或普通解析；覆盖 agent 集合为空的既有语义，并验证既有用户权限校验未被绕过。
5. 使用仅含单值 `dataSetId` 的真实响应形状，验证跨组勾选、按 ID 去重及取消；发送的文本是输入的问题而非推荐项/组名拼接。验证手动编辑、选择推荐文本、切换助理后绑定清空；结果刷新、旧异步响应和发送后清理均符合 B.2。
6. 类型声明补齐后无 TS 报错；报告准确命令与结果，不将 mock 测试冒充真实端到端。

## 与相关 Skill 的关系

- 本 Skill 负责"输入联想多数据集绑定 → dataSetIds → 不跳过拆解"；
- 拆解算法、分组、模型安全回退见 `multi-dataset-query-decomposition`；
- 两者搭配：本 Skill 保证绑定不阻断拆解，后者保证拆解本身正确。

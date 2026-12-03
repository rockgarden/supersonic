# 真实模型评估：多数据集拆解判断与覆盖评估

离线直连 LLM API（OpenAI 兼容 `chat/completions`），重放拆解必要性判断和拆解计划提示词，并评估意图识别与需求覆盖的设计契约。脚本不是线上规划器的端到端重放。
计量口径遵循 `.github/skills/decomposition-necessity-evaluation/SKILL.md`。

> 仅使用**明确授权**的测试环境、合成数据与已配置的模型；
> 绝不把源码、日志、密钥或业务问题发送到未授权的第三方；不启动、停止或修改共享服务。

## 目录

| 文件                     | 说明                                                          |
| ------------------------ | ------------------------------------------------------------- |
| `evaluate.py`            | 评估运行器（标准库实现，无第三方依赖）                        |
| `prompts.py`             | 与 Java 端逐字一致的 prompt 常量 + 渲染/判定辅助函数          |
| `check_prompt_sync.py`   | 提示词同步检查：对比 `prompts.py` 与 `NL2SQLParser.java` 常量  |
| `datasets.json`          | 合成数据集 schema（用于组装候选数据集概要）                   |
| `seed_cases.json`        | 冻结的拆解必要性/计划标注案例（10 例，覆盖技能全部 9 类）     |
| `seed_intent_cases.json` | 冻结的意图识别标注案例（7 例）                                |
| `config.example.json`    | 模型配置模板（复制为 `config.local.json` 后填写，勿提交密钥） |

Agent 可使用默认关闭的 `QUERY_PLANNER` 主场景；旧 `INTENT_ANALYSIS`、`QUERY_DECOMPOSE_NECESSITY`、`QUERY_DECOMPOSE` 配置仍可独立生效。真实模型评估需记录实际启用的场景和模型，并分别报告误拦、漏拆、误拆、需求覆盖与延迟；脚本 dry-run 或 mock 不代表真实模型验收。

## 快速开始

```bash
# 1. 配置模型（用户提供 baseUrl / apiKey / modelName）
cp config.example.json config.local.json   # 然后填写你的模型参数

# 2. 冒烟自测（内置确定性桩模型，不调用外部端点）
python evaluate.py --dry-run --scope all

# 3. 真实模型评估
python evaluate.py --config config.local.json --scope all

# 4. 生成待人工核验的最终覆盖率标注文件
python evaluate.py --config config.local.json --scope plan --annotate
# 回填 verdict（covered/not/na）后：
python evaluate.py --final-coverage outputs/annotation_*.jsonl
```

## 命令与参数

| 参数               | 说明                                                    |
| ------------------ | ------------------------------------------------------- |
| `--config`         | 模型配置 JSON（默认 `config.json`；`--dry-run` 时忽略） |
| `--cases`          | 拆解标注集（默认 `seed_cases.json`）                    |
| `--intent-cases`   | 意图标注集（默认 `seed_intent_cases.json`）             |
| `--datasets`       | 数据集 schema（默认 `datasets.json`）                   |
| `--scope`          | `necessity` / `plan` / `intent` / `all`（默认 `all`）   |
| `--mode`           | `legacy`（默认，至少两个候选）或 `planner`（允许单候选） |
| `--outdir`         | 输出目录（默认 `outputs/`，已 gitignore）               |
| `--dry-run`        | 用确定性桩模型自测，不调用外部端点                      |
| `--skip-sync-check` | 跳过 prompts.py 与 NL2SQLParser.java 的提示词同步检查   |
| `--annotate`       | 生成待人工回填 `verdict` 的最终覆盖率标注 JSONL         |
| `--final-coverage` | 读取已回填标注，计算最终问题覆盖率                      |

## 评估指标（口径）

- **漏拆率** = 标注需多次查询但决策不拆解的案例数 / 有效需多次查询案例数。
- **误拆率** = 标注一次查询即可但进入拆解计划的案例数 / 有效单次查询案例数。
- **原子需求召回覆盖率** = 至少召回一个可满足数据集的可支持需求数 / 全部可支持需求数
  （替代候选命中一个即可；候选缺失需求单列，不算作召回失败也**不算作成功**）。
- **最终问题覆盖率** = 人工核验为 covered 的需求数 / 已核验需求数；NA（不支持能力）不计入分母。
- **单独报告**（不并入二分类分母）：候选缺失、不支持 JOIN、无效输出、模型异常、类别无法归类跳过。

> 候选数量、标点、数据集 ID 合法性、子问题数量与 mock 测试均不能证明完整覆盖；
> 覆盖率必须结合人工核验。单次运行受模型随机参数影响，应按需多次运行并记录模型版本与参数，
> 样本量不足时不得把观察差异视为显著结论。

## 离线重放与线上逻辑的一致性

- `DECOMPOSE_NECESSITY_INSTRUCTION` / `QUERY_DECOMPOSE_INSTRUCTION` 逐字复制自
  `chat/server/src/main/java/com/tencent/supersonic/chat/server/parser/NL2SQLParser.java`
  （第 76-94 行常量）。
- 必要性解析复刻 `parseNecessityDecision`：裸 `true`/`false`、单元素 JSON 数组、
  JSON 对象 `needs_decompose` 布尔字段，其余视为无法解析（返回 `None`）。
- 最终分支复刻 `checkDecomposeNecessity`：仅"明确 false 且无多问号段"才不拆解；
  无法解析时保守进入拆解。多问号兜底复刻 `hasMultipleQuestions`（忽略 HTTP(S) URL 中的问号）。
- 子问题校验复刻 `validateSubQuestions`（id 连续、dataSetId ∈ 候选、长度上限、
  无重复、`{{slot}}` 占位与 dependsOn 规则等）。
- `--mode legacy` 下候选数量 < 2 时跳过计划；`--mode planner` 接受单候选。两者都不据此证明覆盖完整。

## 提示词更新后如何同步（重要）

`DECOMPOSE_NECESSITY_INSTRUCTION` / `QUERY_DECOMPOSE_INSTRUCTION` 必须与 Java 端
**逐字一致**，否则离线评估结果不反映线上行为。它们从
`chat/server/.../parser/NL2SQLParser.java` 复制。当 Java 代码中的提示词更新后：

```bash
# 1. 把 NL2SQLParser.java 中最新的字符串常量复制到 prompts.py 同名常量
#    （注意保留 \n 换行、{{question}}/{{candidate_datasets}} 占位符、末尾 \nJSON：）

# 2. 运行同步检查，确认两条常量与 Java 完全一致（exit 0 = 一致）
python check_prompt_sync.py
# [OK] DECOMPOSE_NECESSITY_INSTRUCTION
# [OK] QUERY_DECOMPOSE_INSTRUCTION

# 3. 运行真实评估前会自动做同样检查：发现漂移会直接中止（不会用旧 prompt 跑出新结果）
python evaluate.py --config config.local.json --scope all
#    （如确需在未同步时运行：--skip-sync-check，但结果不代表线上行为）
```

**同步后必须复核冻结标注**：提示词改动可能改变模型判定（如"候选缺失返回 true"、
"同一数据集多指标不拆解"）。`seed_cases.json` / `seed_intent_cases.json` 中的
`expected.*` 标注要与新行为核对；标注应冻结于提示词修订，运行原始输出 JSON 中会记录
`javaParserRevision`（NL2SQLParser.java 最近一次 git 修订号）便于追溯。

`check_prompt_sync.py` 也支持 `--json` 输出与 `--java <path>` 指定 Java 文件路径
（便于在流水线/CI 中做门禁）。

> 评估脚本中的 `INTENT_ANALYSIS_INSTRUCTION` / `REQUIREMENT_COVERAGE_INSTRUCTION` 是
> 独立设计契约提示词，**不在**自动同步检查范围内，维护时手动对照
> `.github/skills/intent-recognition-coverage/SKILL.md`。

## 意图识别与需求覆盖（设计契约）

`INTENT_ANALYSIS_INSTRUCTION` / `REQUIREMENT_COVERAGE_INSTRUCTION` 依据
`.github/skills/intent-recognition-coverage/SKILL.md` 定义的输出契约撰写
（`intent: DATA_QUERY|NON_DATA_QUERY|UNCERTAIN`，覆盖三态
`SUPPORTED|UNSUPPORTED|UNCERTAIN`）。

Java 已有意图与覆盖判断，但脚本单独调用覆盖提示词，并不复刻线上逐需求召回、权限、分流及执行。其结果不能作为 `QUERY_PLANNER` 端到端验收。

## 安全与隐私

- `config.local.json` 与 `outputs/` 已在仓库 `.gitignore` 中排除；请勿提交任何含密钥的配置。
- 评估只发送标注问题与合成数据集概要（不含真实源码/日志），且仅发往你配置的 endpoint。
- Python 标准库实现（`urllib`），不引入 requests/openai 等第三方依赖，便于审计。

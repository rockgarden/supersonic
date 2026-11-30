# -*- coding: utf-8 -*-
"""与 NL2SQLParser.java 中 LLM 调用保持一致的 Prompt 模板。

- DECOMPOSE_NECESSITY_INSTRUCTION / QUERY_DECOMPOSE_INSTRUCTION
  逐字复制自 chat/server/.../parser/NL2SQLParser.java 第 76-94 行的常量，
  用于离线重放线上完全相同的提示词；
- INTENT/COVERAGE prompt 依据 intent-recognition-coverage 技能定义的
  输出契约（JSON：intent / requirements[source] / coverages[SUPPORTED|UNSUPPORTED|UNCERTAIN]）撰写，
  该节点在代码中尚未实现，评估时如需对应未来实现请同步维护。
"""

import re

# ---------- 拆解必要性判定（与 Java DECOMPOSE_NECESSITY_INSTRUCTION 一致） ----------
DECOMPOSE_NECESSITY_INSTRUCTION = (
    "#任务：判断完整用户请求是否需要拆成多个查询步骤。逐项检查用户要求，不得忽略任何部分。"
    "\n#规则："
    "\n1. 多个需要分别查询的独立问题，即使不合并结果，或后续查询依赖前一查询结果，返回 true。"
    "\n2. 仅当可以确认现有普通解析能用一个数据集的一次查询覆盖全部要求时，返回 false。"
    "同一数据集的多个指标、筛选条件或时间范围若可在一次查询中完成，不应仅因项目数量而拆解。"
    "\n3. 无法确认完整覆盖、候选缺失或字段是否支持时返回 true。"
    "候选分数仅表示相关性，不代表低分数据集无关或候选已完整。"
    "\n4. 不得虚构数据集、字段或跨数据集 JOIN；判断需要拆解不代表系统能够合并或完成该请求。"
    "\n5. 只返回 JSON：{\"needs_decompose\": true或false, \"reason\": \"简述覆盖的要求和判断依据\"}。"
    "\n用户问题：{{question}}\n候选数据集：\n{{candidate_datasets}}\nJSON："
)

# ---------- 拆解计划生成（与 Java QUERY_DECOMPOSE_INSTRUCTION 一致） ----------
QUERY_DECOMPOSE_INSTRUCTION = (
    "将用户问题拆解成可独立查询的子问题。只返回 JSON 数组，每项包含从 1 开始连续编号的 id、dataSetId、"
    "rewrittenQuestion；依赖项可包含 dependsOn（前序子问题 id）和 dependencySlot，"
    "dependsOn 必须是整数或 null，禁止使用数组；不能输出 []；"
    "rewrittenQuestion 中依赖占位符必须且只能使用 {{slot}}，禁止使用 {{1}}、{{2}} 等编号占位符；"
    "dependencySlot 必须填写上游查询结果中真实存在的列名，例如 page、页面；"
    "仅当后续问题确实需要上游结果且对应相同业务字段时才设置依赖；互不相关的问题必须独立查询。"
    "完整覆盖用户提出的每一个独立问题，不得只拆解其中一部分。"
    "只能使用候选数据集，"
    "保留用户的指标、过滤、时间、粒度和语言，不补造条件或字段。"
    "\n用户问题：{{question}}\n候选数据集：\n{{candidate_datasets}}\nJSON："
)

# ---------- 意图与需求分析（依据 intent-recognition-coverage 技能契约） ----------
INTENT_ANALYSIS_INSTRUCTION = (
    "#任务：判断用户输入是否为数据查询。"
    "\n#规则："
    "\n1. 非数据查询（问候、闲聊、写作、代码等）返回 NON_DATA_QUERY，requirements 为空数组。"
    "\n2. 数据查询：抽取每个不可再分的原子需求，requirements 每项包含 id（从 1 开始连续）、"
    "source（用户原文中的连续子串）、description。"
    "\n3. 无法判断时返回 UNCERTAIN。"
    "\n4. 只返回 JSON：{\"intent\": \"DATA_QUERY|NON_DATA_QUERY|UNCERTAIN\", "
    "\"requirements\": [{\"id\":1,\"source\":\"...\",\"description\":\"...\"}], \"reason\":\"...\"}。"
    "\n用户问题：{{question}}\n候选数据集：\n{{candidate_datasets}}\nJSON："
)

# ---------- 需求级覆盖判断（三态，依据 intent-recognition-coverage 技能） ----------
REQUIREMENT_COVERAGE_INSTRUCTION = (
    "#任务：基于候选数据集对每个原子需求判定覆盖状态。"
    "\n#规则："
    "\n1. SUPPORTED：候选数据集的字段、指标、时间、筛选可满足该需求。"
    "\n2. UNSUPPORTED：在已检查授权范围内有足够依据确认无法满足；"
    "需要跨数据集 JOIN/计算的需求单独标记为 UNSUPPORTED（执行能力）。"
    "\n3. UNCERTAIN：候选为空、fallback/低分候选、元数据不足、模型失败或歧义。"
    "\n4. 只返回 JSON：{\"coverages\":[{\"id\":1,\"status\":\"SUPPORTED|UNSUPPORTED|UNCERTAIN\","
    "\"reason\":\"...\"}]}。"
    "\n用户问题：{{question}}\n原子需求：\n{{requirements}}\n候选数据集：\n{{candidate_datasets}}\nJSON："
)

# 与 Java URL_PATTERN 一致：\bhttps?://[a-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+
URL_PATTERN = re.compile(r"(?i)\bhttps?://[a-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+")
QUESTION_SPLIT_PATTERN = re.compile(r"[?？]+")
MARKDOWN_FENCE_PATTERN = re.compile(r"```(?:json)?\s*(.*?)```", re.S)


def render(instruction, variables):
    """等价于 langchain4j PromptTemplate.from(instruction).apply(variables)。"""
    text = instruction
    for key, value in variables.items():
        text = text.replace("{{" + key + "}}", str(value))
    return text


def build_candidate_summary(datasets):
    """复刻 NL2SQLParser.buildCandidateSummary 的输出格式。

    datasets: [{id, name, score, description, metrics, dimensions}]
      metrics/dimensions: [{name, biz_name, alias, description}]
    """
    lines = []
    for dataset in datasets:
        head = "dataSetId=%s, name=%s, score=%s" % (
            dataset["id"], dataset.get("name", ""), dataset.get("score", ""))
        if dataset.get("description"):
            head += ", description=" + dataset["description"]
        lines.append(head)
        lines.append("Metrics:" + _elements(dataset.get("metrics", [])))
        lines.append("Dimensions:" + _elements(dataset.get("dimensions", [])))
        lines.append("")
    return "\n".join(lines)


def _elements(elements):
    parts = []
    for element in sorted(elements, key=lambda e: e.get("name", "")):
        text = " [" + element.get("name", "") + "]"
        if element.get("biz_name"):
            text += " (" + element["biz_name"] + ")"
        if element.get("alias"):
            text += " alias=" + ",".join(element["alias"])
        if element.get("description"):
            text += " - " + element["description"]
        parts.append(text)
    return "".join(parts)


def strip_fences(text):
    """去掉模型常输出的 ```json ... ``` 围栏，便于严格 JSON 解析。"""
    match = MARKDOWN_FENCE_PATTERN.search(text or "")
    return match.group(1).strip() if match else (text or "").strip()


def has_multiple_questions(question):
    """复刻 NL2SQLParser.hasMultipleQuestions：忽略 URL 后按 [?？] 分段，
    存在两个及以上含字母/数字的段即视为多问号兜底。"""
    without_urls = URL_PATTERN.sub(" ", question or "")
    segments = QUESTION_SPLIT_PATTERN.split(without_urls)
    count = sum(1 for segment in segments if any(c.isalnum() for c in segment))
    return count > 1

# -*- coding: utf-8 -*-
"""与 Java PromptRegistry 同源的 Prompt 加载与渲染工具。

- DECOMPOSE_NECESSITY_INSTRUCTION / QUERY_DECOMPOSE_INSTRUCTION / INTENT_ANALYSIS_INSTRUCTION
  直接从 ``common/src/main/resources/prompts`` 读取，与线上 Java 服务保持单一事实源，
  不再手工复制 Java 常量；
- REQUIREMENT_COVERAGE_INSTRUCTION 为离线评测专用设计契约提示词，保留在本地。
"""

import re

from prompt_loader import DEFAULT_PROFILE, PromptStore, render_template, short_sha256

_DEFAULT_STORE = PromptStore()

# ---------- 从单一事实源加载默认基线提示词 ----------
DECOMPOSE_NECESSITY_INSTRUCTION = _DEFAULT_STORE.resolve(
    "QUERY_DECOMPOSE_NECESSITY", DEFAULT_PROFILE)["template"]
QUERY_DECOMPOSE_INSTRUCTION = _DEFAULT_STORE.resolve(
    "QUERY_DECOMPOSE", DEFAULT_PROFILE)["template"]
INTENT_ANALYSIS_INSTRUCTION = _DEFAULT_STORE.resolve(
    "INTENT_ANALYSIS", DEFAULT_PROFILE)["template"]

# ---------- 需求级覆盖判断（三态，离线评测契约） ----------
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


def load_eval_prompts(profile=DEFAULT_PROFILE, override_dir=None):
    """按 profile 与可选外部覆盖目录加载评测所需提示词及其指纹元数据。"""
    store = PromptStore(override_dir=override_dir)
    defs = {
        "QUERY_DECOMPOSE_NECESSITY": store.resolve("QUERY_DECOMPOSE_NECESSITY", profile),
        "QUERY_DECOMPOSE": store.resolve("QUERY_DECOMPOSE", profile),
        "INTENT_ANALYSIS": store.resolve("INTENT_ANALYSIS", profile),
    }
    templates = {k: v["template"] for k, v in defs.items()}
    templates["REQUIREMENT_COVERAGE"] = REQUIREMENT_COVERAGE_INSTRUCTION
    metadata = {
        k: {
            "id": v["id"],
            "profile": v["profile"],
            "source": v["source"],
            "location": v["location"],
            "revision": v["revision"],
            "contentHash": v["contentHash"],
            "fingerprint": v["fingerprint"],
            "literalPlaceholders": v["literalPlaceholders"],
        }
        for k, v in defs.items()
    }
    metadata["REQUIREMENT_COVERAGE"] = {
        "id": "REQUIREMENT_COVERAGE",
        "profile": DEFAULT_PROFILE,
        "source": "EVAL_LOCAL",
        "location": "evaluation/model_eval/prompts.py",
        "revision": 1,
        "contentHash": short_sha256(REQUIREMENT_COVERAGE_INSTRUCTION),
        "fingerprint": "REQUIREMENT_COVERAGE@default:eval_local#%s" % short_sha256(
            REQUIREMENT_COVERAGE_INSTRUCTION),
        "literalPlaceholders": [],
    }
    return templates, metadata


def render(instruction, variables, literal_placeholders=None):
    """等价于 Java PromptRenderer.renderText（单次正则替换，避免嵌套误展开）。"""
    return render_template(instruction, variables, literal_placeholders=literal_placeholders)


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

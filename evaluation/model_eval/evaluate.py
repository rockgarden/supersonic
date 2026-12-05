#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""真实模型评估：多数据集拆解判断与覆盖评估（离线直连 LLM API）。

依据 .github/skills/decomposition-necessity-evaluation 的计量口径：
- 漏拆率 / 误拆率（二分类分母仅含"明确可判定"案例：单问题/多问号/无问号多问题/
  同数据集多指标/可替代候选/独立跨数据集/依赖查询）；
- 原子需求召回覆盖率（候选召回是否至少命中一个可满足该需求的数据集）；
- 最终问题覆盖率（需人工逐项核验计划/回答后回填标注计算）；
- 候选缺失、不支持 JOIN、无效输出、异常、跳过、回退与 warning 单独报告，
  不强行并入二分类分母。

使用方式（模型配置由使用者提供，绝不写入 apiKey 到输出）：
  python evaluate.py --config config.json --scope necessity
  python evaluate.py --config config.json --scope plan --annotate
  python evaluate.py --config config.json --scope intent --intent-cases seed_intent_cases.json
  python evaluate.py --config config.json --final-coverage annotation.jsonl

默认离线直连 LLM；--dry-run 使用内置确定性桩模型自测计量管线（不调用外部端点）。
"""

from __future__ import print_function

import argparse
import copy
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime

from pathlib import Path

from check_prompt_sync import SYNCED_CONSTANTS, check_sync
from prompts import (
    DECOMPOSE_NECESSITY_INSTRUCTION,
    INTENT_ANALYSIS_INSTRUCTION,
    QUERY_DECOMPOSE_INSTRUCTION,
    REQUIREMENT_COVERAGE_INSTRUCTION,
    build_candidate_summary,
    has_multiple_questions,
    load_eval_prompts,
    render,
    strip_fences,
)

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
JAVA_PARSER = os.path.join(BASE_DIR, "..", "..", "chat", "server", "src", "main",
                           "java", "com", "tencent", "supersonic", "chat", "server",
                           "parser", "NL2SQLParser.java")

APP_KEY_QUERY_DECOMPOSE = "QUERY_DECOMPOSE"
APP_KEY_DECOMPOSE_NECESSITY = "QUERY_DECOMPOSE_NECESSITY"
APP_KEY_INTENT_ANALYSIS = "INTENT_ANALYSIS"
MAX_DECOMPOSE_DATASETS = 8
MAX_DECOMPOSE_SUBQUESTIONS = 8
MAX_DECOMPOSE_QUESTION_LENGTH = 2000
MAX_DECOMPOSE_NECESSITY_PROMPT_LENGTH = 4000

# 明确可判定、可计入漏拆/误拆二分类分母的类别
RATE_CATEGORIES = {
    "单问题", "多问号单意图", "无问号多问题", "同数据集多指标",
    "可替代候选", "独立跨数据集", "依赖查询",
}
# 单独报告、不入二分类分母的类别
SEPARATE_CATEGORIES = {"候选缺失", "不支持 JOIN"}


# ---------------------------------------------------------------------------
# 模型调用：OpenAI 兼容 chat/completions，仅用标准库
# ---------------------------------------------------------------------------
class LLMClient(object):
    def __init__(self, config):
        self.provider = config.get("provider", "OPEN_AI")
        self.base_url = (config.get("baseUrl") or "").rstrip("/")
        self.api_key = config.get("apiKey") or ""
        self.model_name = config.get("modelName") or ""
        self.temperature = config.get("temperature", 0.0)
        self.timeout = config.get("timeOut") or 60
        self.max_retries = config.get("maxRetries") or 3
        self.extra_headers = config.get("requestHeaders") or {}

    def _endpoint(self):
        if self.base_url.endswith("/chat/completions"):
            return self.base_url
        return self.base_url + "/chat/completions"

    def complete(self, system_instruction, user_message):
        if not self.base_url or not self.api_key or not self.model_name:
            raise RuntimeError(
                "model configuration is incomplete: baseUrl/apiKey/modelName are required")
        payload = {
            "model": self.model_name,
            "messages": [
                {"role": "system", "content": system_instruction},
                {"role": "user", "content": user_message},
            ],
            "temperature": self.temperature,
        }
        headers = {
            "Content-Type": "application/json",
            "Authorization": "Bearer " + self.api_key,
        }
        headers.update(self.extra_headers)
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        last_error = None
        for attempt in range(self.max_retries + 1):
            try:
                request = urllib.request.Request(
                    self._endpoint(), data=body, headers=headers, method="POST")
                with urllib.request.urlopen(request, timeout=self.timeout) as resp:
                    result = json.loads(resp.read().decode("utf-8"))
                return result["choices"][0]["message"]["content"]
            except (urllib.error.URLError, urllib.error.HTTPError, KeyError,
                    json.JSONDecodeError, IndexError, OSError) as exc:
                last_error = exc
                if attempt < self.max_retries:
                    time.sleep(min(2 ** attempt, 8))
        raise RuntimeError("model call failed after %d attempts: %s"
                           % (self.max_retries, last_error))


class StubModel(object):
    """确定性桩模型：按 seed 案例的 expected 标签返回，用于 --dry-run 自测计量管线。"""

    SUPPORTED = ["过去30天部门访问次数是多少？", "部门访问次数是多少？？？",
                 "查看 https://example.com/report?type=visit 页面上的部门访问次数是多少？",
                 "各部门访问次数和访客数分别是多少？", "上周销售额是多少？",
                 "你好，请问你是谁？", "帮我写一首关于夏天的诗"]

    def __init__(self, cases_by_question, intent_cases_by_question, prompt_templates=None):
        self.cases = cases_by_question
        self.intent_cases = intent_cases_by_question
        self.prompt_templates = prompt_templates or {
            "QUERY_DECOMPOSE_NECESSITY": DECOMPOSE_NECESSITY_INSTRUCTION,
            "QUERY_DECOMPOSE": QUERY_DECOMPOSE_INSTRUCTION,
            "INTENT_ANALYSIS": INTENT_ANALYSIS_INSTRUCTION,
            "REQUIREMENT_COVERAGE": REQUIREMENT_COVERAGE_INSTRUCTION,
        }

    @staticmethod
    def _extract_question(user_message):
        for marker in ("\n用户问题：", "\n用户输入：", "\nUser Question: ", "\nUser Input: "):
            if marker in user_message:
                return user_message.split(marker)[-1].split("\n")[0].strip()
        return user_message.strip()

    def complete(self, system_instruction, user_message):
        question = self._extract_question(user_message)
        if system_instruction == self.prompt_templates.get("QUERY_DECOMPOSE_NECESSITY"):
            case = self.cases.get(question)
            if case is None:
                return json.dumps({"needs_decompose": True,
                                   "reason": "无法匹配案例，保守返回 true"}, ensure_ascii=False)
            needs = case["expected"]["needsDecompose"]
            return json.dumps({"needs_decompose": needs,
                               "reason": "stub decision for %s" % case["id"]}, ensure_ascii=False)
        if system_instruction == self.prompt_templates.get("QUERY_DECOMPOSE"):
            case = self.cases.get(question)
            return self._stub_plan(case)
        if system_instruction == self.prompt_templates.get("INTENT_ANALYSIS"):
            case = self.intent_cases.get(question)
            if case is None:
                return json.dumps({"intent": "UNCERTAIN", "requirements": [],
                                   "reason": "no intent stub"}, ensure_ascii=False)
            expected = case["expected"]
            requirements = []
            for req in expected.get("requirements", []):
                source = case["question"]
                requirements.append({"id": req["id"], "source": source,
                                     "description": req.get("description", "")})
            return json.dumps({"intent": expected["intent"], "requirements": requirements,
                               "reason": "stub intent for %s" % case["id"]}, ensure_ascii=False)
        if system_instruction == self.prompt_templates.get("REQUIREMENT_COVERAGE"):
            case = self.intent_cases.get(question)
            coverages = []
            if case is not None:
                for req in case["expected"].get("requirements", []):
                    coverages.append({"id": req["id"], "status": req.get("coverage", "SUPPORTED"),
                                      "reason": "stub coverage"})
            return json.dumps({"coverages": coverages}, ensure_ascii=False)
        raise RuntimeError("unrecognized instruction for stub")

    def _stub_plan(self, case):
        if case is None:
            return "[]"
        requirements = case.get("requirements", [])
        plan = []
        for idx, req in enumerate(requirements, start=1):
            satisfiable = [ds for ds in req.get("satisfiableDataSets", [])
                           if ds in case.get("candidateDataSetIds", [])]
            if not satisfiable:
                continue
            plan.append({
                "id": idx,
                "dataSetId": satisfiable[0],
                "rewrittenQuestion": "%s（第%d问）" % (case["question"], idx),
            })
        return json.dumps(plan, ensure_ascii=False)


# ---------------------------------------------------------------------------
# 与 NL2SQLParser.java 一致的判定/校验逻辑（离线重放）
# ---------------------------------------------------------------------------
def parse_necessity_decision(output):
    """复刻 NL2SQLParser.parseNecessityDecision。"""
    if output is None or not output.strip():
        return None
    text = strip_fences(output)
    if text.lower() == "true":
        return True
    if text.lower() == "false":
        return False
    try:
        value = json.loads(text)
        if isinstance(value, list) and len(value) == 1:
            value = value[0]
        if isinstance(value, dict) and isinstance(value.get("needs_decompose"), bool):
            return value["needs_decompose"]
    except (ValueError, TypeError):
        pass
    return None


def final_necessity(parsed, question):
    """复刻 checkDecomposeNecessity 的最终分支：
    仅“明确 false 且无多问号段”才回退普通解析，其余（true/无法解析/多问号）进入拆解计划。"""
    if parsed is False and not has_multiple_questions(question):
        return False
    return True


def load_json(path):
    with open(path, "r", encoding="utf-8") as handle:
        return json.load(handle)


def dataset_by_id(datasets, dataset_id):
    return datasets.get(str(dataset_id))


def build_candidate_list(datasets, candidate_ids):
    result = []
    for dataset_id in candidate_ids:
        dataset = dataset_by_id(datasets, dataset_id)
        if dataset is not None:
            entry = dict(dataset)
            entry["score"] = entry.get("score", 0.0)
            result.append(entry)
    return result


def validate_sub_questions(sub_questions, allowed_dataset_ids):
    """复刻 NL2SQLParser.validateSubQuestions 的结构校验（返回错误信息或 None）。"""
    if not sub_questions or len(sub_questions) > MAX_DECOMPOSE_SUBQUESTIONS:
        return "empty or oversized subquestion list"
    unique_questions = set()
    for index, sub in enumerate(sub_questions):
        if not isinstance(sub, dict):
            return "missing, invalid, or unauthorized subquestion fields"
        question_id = sub.get("id")
        dataset_id = sub.get("dataSetId")
        rewritten = sub.get("rewrittenQuestion")
        if question_id != index + 1 or dataset_id is None \
                or dataset_id not in allowed_dataset_ids \
                or not rewritten or len(rewritten) > MAX_DECOMPOSE_QUESTION_LENGTH:
            return "missing, invalid, or unauthorized subquestion fields"
        deduplication_key = "%s\n%s" % (dataset_id, rewritten.strip())
        if deduplication_key in unique_questions:
            return "duplicate subquestion"
        unique_questions.add(deduplication_key)
        without_slot = rewritten.replace("{{slot}}", "")
        if "{{" in without_slot or "}}" in without_slot:
            return "invalid dependency placeholder"
        depends_on = sub.get("dependsOn")
        if depends_on is not None:
            if not isinstance(depends_on, int) or depends_on < 1 \
                    or depends_on >= question_id \
                    or not sub.get("dependencySlot") \
                    or "{{slot}}" not in rewritten:
                return "invalid dependency or slot reference"
        else:
            if sub.get("dependencySlot") is not None \
                    or "{{slot}}" in rewritten:
                return "slot specified without a dependency"
    return None


# ---------------------------------------------------------------------------
# 计量
# ---------------------------------------------------------------------------
def run_necessity(client, datasets, case, instruction=None):
    """离线重放必要性判定：返回 (decision, raw, error)。decision 为最终分支（True=拆解）。"""
    effective_instruction = instruction or DECOMPOSE_NECESSITY_INSTRUCTION
    candidate_ids = case.get("candidateDataSetIds", [])
    candidates = build_candidate_list(datasets, candidate_ids)
    variables = {
        "question": case["question"],
        "candidate_datasets": build_candidate_summary(candidates),
    }
    prompt = render(effective_instruction, variables)
    raw = None
    error = None
    parsed = None
    try:
        raw = client.complete(effective_instruction, prompt)
    except Exception as exc:  # noqa: BLE001 - 任何异常都被记录并保守处理
        error = "%s: %s" % (type(exc).__name__, exc)
    if error is None:
        parsed = parse_necessity_decision(raw)
    decision = final_necessity(parsed, case["question"])
    return {
        "caseId": case["id"],
        "category": case.get("category"),
        "candidateCount": len(candidates),
        "raw": raw,
        "parsed": parsed,
        "decision": decision,
        "error": error,
        "invalidOutput": error is None and parsed is None,
    }


def run_plan(client, datasets, case, instruction=None, literal_placeholders=None):
    """离线重放拆解计划生成：返回 (plan, validationError, raw, error)。"""
    effective_instruction = instruction or QUERY_DECOMPOSE_INSTRUCTION
    literals = literal_placeholders if literal_placeholders is not None else ("slot", "1", "2")
    candidate_ids = case.get("candidateDataSetIds", [])
    candidates = build_candidate_list(datasets, candidate_ids)
    variables = {
        "question": case["question"],
        "candidate_datasets": build_candidate_summary(candidates),
    }
    prompt = render(effective_instruction, variables, literal_placeholders=literals)
    raw = None
    error = None
    plan = None
    try:
        raw = client.complete(effective_instruction, prompt)
    except Exception as exc:  # noqa: BLE001
        error = "%s: %s" % (type(exc).__name__, exc)
    validation_error = None
    if error is None:
        try:
            plan = json.loads(strip_fences(raw))
            validation_error = validate_sub_questions(plan, set(candidate_ids))
        except (ValueError, TypeError) as exc:
            plan = None
            validation_error = "model output is not valid JSON: %s" % exc
    return {
        "caseId": case["id"],
        "raw": raw,
        "plan": plan,
        "validationError": validation_error,
        "error": error,
    }


def run_intent(client, datasets, case, instruction=None, coverage_instruction=None):
    """离线重放意图分析 + 需求覆盖判定。"""
    effective_instruction = instruction or INTENT_ANALYSIS_INSTRUCTION
    effective_coverage = coverage_instruction or REQUIREMENT_COVERAGE_INSTRUCTION
    candidate_ids = case.get("candidateDataSetIds", [])
    candidates = build_candidate_list(datasets, candidate_ids)
    variables = {
        "question": case["question"],
        "candidate_datasets": build_candidate_summary(candidates),
    }
    prompt = render(effective_instruction, variables)
    raw = None
    error = None
    intent = None
    requirements = []
    try:
        raw = client.complete(effective_instruction, prompt)
    except Exception as exc:  # noqa: BLE001
        error = "%s: %s" % (type(exc).__name__, exc)
    if error is None:
        try:
            result = json.loads(strip_fences(raw))
            intent = result.get("intent")
            requirements = result.get("requirements") or []
        except (ValueError, TypeError) as exc:
            error = "intent output is not valid JSON: %s" % exc
    coverages = None
    coverage_raw = None
    if error is None and intent == "DATA_QUERY" and requirements:
        coverage_prompt = render(effective_coverage, {
            "question": case["question"],
            "requirements": json.dumps(requirements, ensure_ascii=False),
            "candidate_datasets": build_candidate_summary(candidates),
        })
        try:
            coverage_raw = client.complete(effective_coverage, coverage_prompt)
            coverage_result = json.loads(strip_fences(coverage_raw))
            coverages = coverage_result.get("coverages") or []
        except Exception as exc:  # noqa: BLE001
            error = "coverage output is not valid JSON: %s" % exc
    return {
        "caseId": case["id"],
        "raw": raw,
        "intent": intent,
        "requirements": requirements,
        "coverageRaw": coverage_raw,
        "coverages": coverages,
        "error": error,
    }


def requirement_recall_metrics(cases):
    """原子需求召回覆盖率：至少召回一个可满足该需求的数据集的可支持需求 / 全部可支持需求。"""
    supported_total = 0
    supported_hit = 0
    missing_requirements = []  # satisfiableByAny=false 的需求（候选缺失/无法满足）
    for case in cases:
        candidate_ids = set(case.get("candidateDataSetIds", []))
        for req in case.get("requirements", []):
            satisfiable = req.get("satisfiableDataSets", [])
            if not req.get("satisfiableByAny", True) or not satisfiable:
                missing_requirements.append({"caseId": case["id"], "requirement": req})
                continue
            supported_total += 1
            if any(ds in candidate_ids for ds in satisfiable):
                supported_hit += 1
    recall = (supported_hit / supported_total) if supported_total else None
    return {
        "supportedRequirements": supported_total,
        "recalledRequirements": supported_hit,
        "recall": recall,
        "missingRequirements": len(missing_requirements),
        "missingDetail": missing_requirements,
    }


def necessity_rate_metrics(necessity_results):
    """漏拆率/误拆率。仅统计明确可判定类别；候选缺失/不支持 JOIN 单列。"""
    single_total = 0
    single_false_decompose = 0  # 误拆：一次查询即可但进入拆解
    multi_total = 0
    multi_missed = 0  # 漏拆：需要多次查询但决策不拆
    skipped = 0
    invalid = 0
    errors = 0
    separate = []
    for entry in necessity_results:
        category = entry["category"]
        if category in SEPARATE_CATEGORIES:
            separate.append(entry)
            continue
        if entry["error"] is not None:
            errors += 1
            continue
        if entry["parsed"] is None:
            invalid += 1
            continue
        expected = {
            "单问题": False, "多问号单意图": False, "同数据集多指标": False,
            "可替代候选": False, "无问号多问题": True, "独立跨数据集": True,
            "依赖查询": True,
        }.get(category)
        if expected is None:
            skipped += 1
            continue
        if not expected:
            single_total += 1
            if entry["decision"] is True:
                single_false_decompose += 1
        else:
            multi_total += 1
            if entry["decision"] is False:
                multi_missed += 1
    return {
        "missDecomposeRate": (multi_missed / multi_total) if multi_total else None,
        "falseDecomposeRate": (single_false_decompose / single_total) if single_total else None,
        "missDecompose": multi_missed,
        "falseDecompose": single_false_decompose,
        "multiTotal": multi_total,
        "singleTotal": single_total,
        "skipped": skipped,
        "invalidOutput": invalid,
        "errors": errors,
        "separate": separate,
    }


def separate_metrics(separate_entries):
    """候选缺失 / 不支持 JOIN 单独报告。

    “保守处理”定义为：模型无法确认（输出无效/调用失败）或决策为拆解
    （保留回退 warning，不假装能完整回答），即不强行当作可成功执行。
    """
    candidate_missing_total = 0
    candidate_missing_conservative = 0
    join_total = 0
    join_conservative = 0
    for entry in separate_entries:
        conservative = entry["error"] is not None or entry["parsed"] is None \
            or entry["decision"] is True
        if entry["category"] == "候选缺失":
            candidate_missing_total += 1
            if conservative:
                candidate_missing_conservative += 1
        elif entry["category"] == "不支持 JOIN":
            join_total += 1
            if conservative:
                join_conservative += 1
    return {
        "candidateMissingTotal": candidate_missing_total,
        "candidateMissingConservative": candidate_missing_conservative,
        "candidateMissingCorrectRate":
            (candidate_missing_conservative / candidate_missing_total)
            if candidate_missing_total else None,
        "joinUnsupportedTotal": join_total,
        "joinUnsupportedConservative": join_conservative,
        "joinUnsupportedCorrectRate": (join_conservative / join_total) if join_total else None,
    }


def intent_metrics(intent_results):
    """意图分类与需求覆盖判定准确率（逐案例配对比较）。"""
    total = len(intent_results)
    errors = [r for r in intent_results if r["error"]]
    classified = [r for r in intent_results if r["error"] is None]
    ndq_total = 0
    ndq_caught = 0
    dq_total = 0
    dq_correct = 0
    coverage_hit = 0
    coverage_total = 0
    for entry in classified:
        expected = entry["expected"]
        if expected.get("intent") == "NON_DATA_QUERY":
            ndq_total += 1
            if entry["intent"] == "NON_DATA_QUERY":
                ndq_caught += 1
        else:
            dq_total += 1
            if entry["intent"] == expected.get("intent"):
                dq_correct += 1
        expected_by_id = {str(req["id"]): req.get("coverage")
                          for req in expected.get("requirements", [])}
        for coverage in entry.get("coverages") or []:
            coverage_total += 1
            if expected_by_id.get(str(coverage.get("id"))) == coverage.get("status"):
                coverage_hit += 1
    classify_total = ndq_total + dq_total
    return {
        "classifyAccuracy": (ndq_caught + dq_correct) / classify_total
        if classify_total else None,
        "ndqTotal": ndq_total,
        "ndqCaught": ndq_caught,
        "nonDataQueryMissRate": ((ndq_total - ndq_caught) / ndq_total)
        if ndq_total else None,
        "dqTotal": dq_total,
        "dqCorrect": dq_correct,
        "coverageAccuracy": (coverage_hit / coverage_total) if coverage_total else None,
        "coverageHit": coverage_hit,
        "coverageTotal": coverage_total,
        "errors": len(errors),
        "total": total,
    }


# ---------------------------------------------------------------------------
# 标注与最终覆盖率
# ---------------------------------------------------------------------------
def build_annotation_rows(plan_results, necessity_results, cases_by_id, intent_results_by_id):
    """为每个需求生成一行待人工核验记录，回填 verdict: covered/not/na。"""
    rows = []
    for case in cases_by_id.values():
        plan = plan_results.get(case["id"])
        for req in case.get("requirements", []):
            covered_candidates = []
            if plan is not None and plan.get("plan"):
                for sub in plan["plan"]:
                    if sub.get("dataSetId") in req.get("satisfiableDataSets", []):
                        covered_candidates.append(sub)
            rows.append({
                "caseId": case["id"],
                "category": case.get("category"),
                "question": case["question"],
                "requirementId": req["id"],
                "requirement": req.get("description"),
                "satisfiableDataSets": req.get("satisfiableDataSets", []),
                "planSubQuestions": covered_candidates,
                "verdict": "",  # 人工填写：covered / not / na
            })
    return rows


def load_annotations(path):
    rows = []
    with open(path, "r", encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def final_coverage_metrics(annotations):
    covered = sum(1 for row in annotations if row.get("verdict") == "covered")
    not_covered = sum(1 for row in annotations if row.get("verdict") == "not")
    na = sum(1 for row in annotations if row.get("verdict") == "na")
    labeled = covered + not_covered
    all_covered_cases = 0
    by_case = {}
    for row in annotations:
        by_case.setdefault(row["caseId"], []).append(row)
    for rows in by_case.values():
        verdicts = [r.get("verdict") for r in rows]
        if verdicts and all(v == "covered" for v in verdicts):
            all_covered_cases += 1
    return {
        "coveredRequirements": covered,
        "notCoveredRequirements": not_covered,
        "naRequirements": na,
        "labeledRequirements": labeled,
        "finalCoverage": (covered / labeled) if labeled else None,
        "allCoveredCases": all_covered_cases,
        "totalAnnotatedCases": len(by_case),
    }


# ---------------------------------------------------------------------------
# 报告
# ---------------------------------------------------------------------------
def fmt_pct(value):
    if value is None:
        return "不可计算（分母为 0）"
    return "%.1f%%" % (value * 100)


def fmt_frac(numerator, denominator):
    if not denominator:
        return "不可计算（分母为 0）"
    return "%.1f%%（%d/%d）" % (numerator / denominator * 100, numerator, denominator)


def build_markdown_report(scope, necessity, rates, separate, recall, intent,
                          final_cov, timestamp, dry_run, prompt_profile="default",
                          prompt_meta=None):
    lines = []
    lines.append("# 真实模型评估报告")
    lines.append("")
    lines.append("- 生成时间：%s" % timestamp)
    lines.append("- 运行模式：%s" % ("dry-run 桩模型（未调用外部端点）" if dry_run else "离线直连 LLM"))
    lines.append("- 评估范围：%s" % scope)
    lines.append("- 提示词 Profile：%s" % prompt_profile)
    if prompt_meta:
        fingerprints = ", ".join(
            meta["fingerprint"] for _, meta in sorted(prompt_meta.items())
        )
        lines.append("- 提示词指纹：%s" % fingerprints)
    lines.append("")
    if necessity:
        lines.append("## 拆解必要性判定")
        lines.append("")
        lines.append("- 漏拆率（需要多次查询却未拆解）：%s" % fmt_frac(
            rates["missDecompose"], rates["multiTotal"]))
        lines.append("- 误拆率（一次查询即可却进入拆解）：%s" % fmt_frac(
            rates["falseDecompose"], rates["singleTotal"]))
        lines.append("- 有效需拆案例数：%d，有效单次案例数：%d" % (
            rates["multiTotal"], rates["singleTotal"]))
        lines.append("- 无效输出：%d，模型调用异常：%d，类别无法归类跳过：%d" % (
            rates["invalidOutput"], rates["errors"], rates["skipped"]))
        lines.append("")
    if separate is not None:
        lines.append("## 候选缺失 / 不支持 JOIN（单独报告，不计入二分类分母）")
        lines.append("")
        lines.append("- 候选缺失案例：%d，模型保守处理（拆解/无法确认）：%s" % (
            separate["candidateMissingTotal"], fmt_frac(
                separate["candidateMissingConservative"],
                separate["candidateMissingTotal"])))
        lines.append("- 不支持 JOIN 案例：%d，保守处理（未假装可执行）：%s" % (
            separate["joinUnsupportedTotal"], fmt_frac(
                separate["joinUnsupportedConservative"],
                separate["joinUnsupportedTotal"])))
        lines.append("")
    if recall is not None:
        lines.append("## 原子需求召回覆盖率")
        lines.append("")
        lines.append("- 可支持原子需求：%d，至少召回一个可满足数据集：%s" % (
            recall["supportedRequirements"], fmt_frac(
                recall["recalledRequirements"],
                recall["supportedRequirements"])))
        lines.append("- 不可支持 / 候选缺失需求：%d（明细见 JSON 输出）" % recall["missingRequirements"])
        lines.append("")
    if final_cov is not None:
        lines.append("## 最终问题覆盖率（人工核验后）")
        lines.append("")
        lines.append("- 已核验需求：%d，覆盖：%d，未覆盖：%d，NA：%d，覆盖率：%s" % (
            final_cov["labeledRequirements"], final_cov["coveredRequirements"],
            final_cov["notCoveredRequirements"], final_cov["naRequirements"],
            fmt_frac(final_cov["coveredRequirements"],
                     final_cov["labeledRequirements"])))
        lines.append("- 全部需求均覆盖的案例：%d / %d" % (
            final_cov["allCoveredCases"], final_cov["totalAnnotatedCases"]))
        lines.append("")
    if intent is not None:
        lines.append("## 意图识别与需求覆盖")
        lines.append("")
        lines.append("- 分类准确率：%s" % fmt_pct(intent["classifyAccuracy"]))
        lines.append("- 非数据查询召回：%s（漏拦率 %s）" % (
            fmt_frac(intent["ndqCaught"], intent["ndqTotal"]),
            fmt_frac(intent["ndqTotal"] - intent["ndqCaught"], intent["ndqTotal"])))
        lines.append("- 数据查询分类正确：%s" % fmt_frac(
            intent["dqCorrect"], intent["dqTotal"]))
        lines.append("- 需求覆盖三态判定准确率：%s" % fmt_frac(
            intent["coverageHit"], intent["coverageTotal"]))
        lines.append("- 输出异常：%d，样例总数：%d" % (intent["errors"], intent["total"]))
        lines.append("")
    lines.append("## 说明")
    lines.append("")
    lines.append("- 候选数量、标点、数据集 ID 合法性、子问题数量与 mock 测试均不能证明完整覆盖；"
                 "覆盖率需结合人工核验。")
    lines.append("- 单次运行结果受模型随机参数影响，需按需多次运行并记录模型版本与参数；"
                 "样本量不足时不得将观察差异视为显著结论。")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
def load_cases_by_question(cases_path):
    data = load_json(cases_path)
    by_question = {}
    cases = []
    for case in data["cases"]:
        by_question[case["question"]] = case
        cases.append(case)
    return cases, by_question


def sanitize(raw_dict):
    """去除可能误入输出的敏感信息（apiKey 等）。"""
    sanitized = copy.deepcopy(raw_dict)
    if "apiKey" in sanitized:
        sanitized["apiKey"] = "***"
    if "secretKey" in sanitized:
        sanitized["secretKey"] = "***"
    return sanitized


def main():
    # Windows 控制台默认非 UTF-8，重配置为标准输出，避免中文乱码
    if sys.stdout and hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description="SuperSonic 真实模型离线评估")
    parser.add_argument("--config", default="config.json", help="模型配置 JSON（baseUrl/apiKey/modelName）")
    parser.add_argument("--cases", default="seed_cases.json", help="拆解评估用冻结标注集")
    parser.add_argument("--intent-cases", default="seed_intent_cases.json", help="意图评估用冻结标注集")
    parser.add_argument("--datasets", default="datasets.json", help="数据集元数据（prompt 候选概要）")
    parser.add_argument("--scope", default="all",
                        choices=["necessity", "plan", "intent", "all"],
                        help="评估范围")
    parser.add_argument("--mode", default="legacy", choices=["legacy", "planner"],
                        help="旧拆解路径或支持单候选的 QUERY_PLANNER 路径")
    parser.add_argument("--outdir", default="outputs", help="输出目录")
    parser.add_argument("--dry-run", action="store_true",
                        help="使用内置确定性桩模型，不调用外部端点")
    parser.add_argument("--profile", default="default",
                        help="提示词语言/语义 Profile（如 default / en-us）")
    parser.add_argument("--prompt-override-dir", default=None,
                        help="可选外部提示词覆盖目录，用于 A/B 对比实验")
    parser.add_argument("--skip-sync-check", action="store_true",
                        help="跳过共享提示词契约校验")
    parser.add_argument("--annotate", action="store_true",
                        help="生成待人工核验的最终覆盖率标注文件（JSONL）")
    parser.add_argument("--final-coverage", metavar="FILE",
                        help="读取已回填 verdict 的标注文件并计算最终问题覆盖率")
    args = parser.parse_args()

    # 共享提示词契约校验（Java 与 Python 共享 common/src/main/resources/prompts）
    sync = None
    if not args.skip_sync_check:
        sync_ok, sync_results = check_sync(
            profile=args.profile, override_dir=args.prompt_override_dir)
        sync = {"ok": sync_ok, "profile": args.profile,
                "constants": sync_results, "checked": True}
        if not sync_ok:
            print("错误：共享提示词契约校验未通过（见 check_prompt_sync.py）。")
            for item in sync_results:
                if item["status"] != "ok":
                    print("  [%s] %s %s" % (
                        item["status"], item["constant"], item.get("detail", "")))
            print("跳过评估；如确需继续运行，请加 --skip-sync-check。")
            return

    prompt_templates, prompt_meta = load_eval_prompts(
        profile=args.profile, override_dir=args.prompt_override_dir)

    base_dir = BASE_DIR
    cases_path = os.path.join(base_dir, args.cases) \
        if not os.path.isabs(args.cases) else args.cases
    intent_cases_path = os.path.join(base_dir, args.intent_cases) \
        if not os.path.isabs(args.intent_cases) else args.intent_cases
    datasets_path = os.path.join(base_dir, args.datasets) \
        if not os.path.isabs(args.datasets) else args.datasets
    output_dir = os.path.join(base_dir, args.outdir) \
        if not os.path.isabs(args.outdir) else args.outdir
    os.makedirs(output_dir, exist_ok=True)

    config = {}
    if not args.dry_run:
        config_path = os.path.join(base_dir, args.config) \
            if not os.path.isabs(args.config) else args.config
        with open(config_path, "r", encoding="utf-8") as handle:
            config = json.load(handle)

    datasets = load_json(datasets_path)
    cases, cases_by_question = load_cases_by_question(cases_path)
    intent_cases, intent_cases_by_question = load_cases_by_question(intent_cases_path)

    if args.dry_run:
        client = StubModel(cases_by_question, intent_cases_by_question,
                           prompt_templates=prompt_templates)
    else:
        client = LLMClient(config)

    timestamp = datetime.now().strftime("%Y%m%d%H%M%S")
    need_necessity = args.scope in ("necessity", "plan", "all")
    need_plan = args.scope in ("plan", "all")
    need_intent = args.scope in ("intent", "all")

    cases_by_id = {case["id"]: case for case in cases}
    necessity_results = []
    plan_results = {}
    intent_results = []
    if need_necessity:
        for case in cases:
            entry = run_necessity(
                client, datasets, case,
                instruction=prompt_templates["QUERY_DECOMPOSE_NECESSITY"])
            necessity_results.append(entry)
        # 必要性与计划阶段需一致：仅在最终决策为拆解且候选数量合法时执行计划
        if need_plan:
            for entry in necessity_results:
                case = cases_by_id[entry["caseId"]]
                minimum_candidates = 1 if args.mode == "planner" else 2
                if entry["decision"] and not entry["error"] \
                        and minimum_candidates <= entry["candidateCount"] <= MAX_DECOMPOSE_DATASETS:
                    plan_results[entry["caseId"]] = run_plan(
                        client, datasets, case,
                        instruction=prompt_templates["QUERY_DECOMPOSE"],
                        literal_placeholders=prompt_meta["QUERY_DECOMPOSE"]["literalPlaceholders"])
                else:
                    reason = None
                    if not entry["decision"]:
                        reason = "skipped: necessity decision is false"
                    elif entry["error"] is not None:
                        reason = "skipped: necessity model error (%s)" % entry["error"]
                    else:
                        reason = "skipped: candidate count %d out of [%d, %d]" % (
                            entry["candidateCount"], minimum_candidates, MAX_DECOMPOSE_DATASETS)
                    plan_results[entry["caseId"]] = {
                        "caseId": entry["caseId"], "raw": None, "plan": None,
                        "validationError": None, "error": reason,
                    }
    if need_intent:
        for case in intent_cases:
            entry = run_intent(
                client, datasets, case,
                instruction=prompt_templates["INTENT_ANALYSIS"],
                coverage_instruction=prompt_templates["REQUIREMENT_COVERAGE"])
            entry["expected"] = case["expected"]
            intent_results.append(entry)

    recall = requirement_recall_metrics(cases)
    rates = necessity_rate_metrics(necessity_results) if need_necessity else None
    separate = separate_metrics(rates["separate"]) if rates else None
    intent_metrics_result = intent_metrics(intent_results) if need_intent else None

    raw_output = {
        "config": sanitize(config),
        "mode": args.mode,
        "dryRun": args.dry_run,
        "promptProfile": args.profile,
        "promptOverrideDir": args.prompt_override_dir,
        "prompts": prompt_meta,
        "promptSyncCheck": sync,
        "necessity": necessity_results if need_necessity else None,
        "plan": plan_results if need_plan else None,
        "intent": intent_results if need_intent else None,
        "recall": recall,
        "rates": rates,
        "separate": separate,
        "intentMetrics": intent_metrics_result,
    }
    raw_path = os.path.join(output_dir, "raw_%s.json" % timestamp)
    with open(raw_path, "w", encoding="utf-8") as handle:
        json.dump(raw_output, handle, ensure_ascii=False, indent=2)

    if args.annotate:
        annotation_rows = build_annotation_rows(
            plan_results, necessity_results,
            {case["id"]: case for case in cases}, {})
        annotation_path = os.path.join(output_dir,
                                       "annotation_%s.jsonl" % timestamp)
        with open(annotation_path, "w", encoding="utf-8") as handle:
            for row in annotation_rows:
                handle.write(json.dumps(row, ensure_ascii=False) + "\n")
        print("标注文件已生成（请回填 verdict: covered/not/na 后运行 --final-coverage）：")
        print("  %s" % annotation_path)

    final_cov = None
    if args.final_coverage:
        annotations = load_annotations(args.final_coverage)
        final_cov = final_coverage_metrics(annotations)

    markdown = build_markdown_report(
        args.scope,
        rates is not None, rates, separate, recall, intent_metrics_result,
        final_cov, timestamp, args.dry_run,
        prompt_profile=args.profile, prompt_meta=prompt_meta)
    report_path = os.path.join(output_dir, "report_%s.md" % timestamp)
    with open(report_path, "w", encoding="utf-8") as handle:
        handle.write(markdown)

    print(markdown)
    print("原始输出与报告已保存至：%s" % output_dir)


if __name__ == "__main__":
    main()

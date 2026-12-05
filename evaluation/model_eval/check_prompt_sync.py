#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""提示词单一事实源契约校验：校验 common/src/main/resources/prompts 中的共享模板。

Java 与 Python 已统一从 ``common/src/main/resources/prompts`` 读取提示词，
本脚本用于快速核验共享模板文件契约与加载一致性：

    python check_prompt_sync.py
    python check_prompt_sync.py --profile en-us --prompt-override-dir /path/to/overrides
"""

from __future__ import print_function

import argparse
import json
import subprocess
import sys
from pathlib import Path

from prompt_loader import BUILTIN_PROMPTS_DIR, DEFAULT_PROFILE, PromptStore, REPO_ROOT

SYNCED_PROMPT_IDS = (
    "QUERY_DECOMPOSE_NECESSITY",
    "QUERY_DECOMPOSE",
    "INTENT_ANALYSIS",
    "S2SQL_PARSER",
    "REWRITE_MULTI_TURN",
    "DATASET_MATCH",
    "DECOMPOSE_DATASET_MATCH",
    "METRIC_DIMENSION_MATCH",
    "REFINE_DATASET",
)
# Backward-compatible export name for evaluate.py callers
SYNCED_CONSTANTS = SYNCED_PROMPT_IDS


def check_sync(java_path=None, python_module="prompts", profile=DEFAULT_PROFILE, override_dir=None):
    """校验共享模板契约并返回 (ok, report)。"""
    store = PromptStore(builtin_dir=BUILTIN_PROMPTS_DIR, override_dir=override_dir)
    contract_errors = store.validate_all()
    results = []
    ok = len(contract_errors) == 0

    all_ids = sorted(set(SYNCED_PROMPT_IDS) | set(store.builtin_defaults.keys()))
    for prompt_id in all_ids:
        try:
            definition = store.resolve(prompt_id, profile)
            results.append({
                "constant": prompt_id,
                "status": "ok",
                "profile": definition["profile"],
                "source": definition["source"],
                "location": definition["location"],
                "contentHash": definition["contentHash"],
                "fingerprint": definition["fingerprint"],
            })
        except KeyError as exc:
            ok = False
            results.append({
                "constant": prompt_id,
                "status": "missing",
                "detail": str(exc),
            })

    for err in contract_errors:
        results.append({
            "constant": "<contract>",
            "status": "contract_error",
            "detail": err,
        })
    return ok, results


def prompts_revision(prompts_dir=BUILTIN_PROMPTS_DIR):
    """共享提示词目录最近一次 git 修订号。"""
    try:
        output = subprocess.check_output(
            ["git", "log", "-1", "--format=%h %ad", "--date=short", "--", str(prompts_dir)],
            cwd=str(REPO_ROOT), stderr=subprocess.DEVNULL, text=True).strip()
        return output or None
    except (OSError, subprocess.SubprocessError):
        return None


def main():
    parser = argparse.ArgumentParser(description="共享提示词单一事实源契约检查")
    parser.add_argument("--json", action="store_true", help="输出机器可读 JSON")
    parser.add_argument("--profile", default=DEFAULT_PROFILE, help="待校验的提示词 profile")
    parser.add_argument("--prompt-override-dir", default=None, help="可选外部覆盖目录")
    args = parser.parse_args()

    ok, results = check_sync(profile=args.profile, override_dir=args.prompt_override_dir)
    revision = prompts_revision()
    summary = {
        "ok": ok,
        "profile": args.profile,
        "promptsDir": str(BUILTIN_PROMPTS_DIR),
        "constants": results,
        "promptsRevision": revision,
        "hint": "共享提示词契约校验通过（Java 与 Python 共享同一份 Markdown 模板）。" if ok
                else "共享提示词存在缺失或契约错误，请修复后再运行评测。",
    }
    if args.json:
        print(json.dumps(summary, ensure_ascii=False, indent=2))
    else:
        for item in results:
            status = "OK" if item["status"] == "ok" else item["status"].upper()
            extra = (" [%s]" % item["fingerprint"]) if item.get("fingerprint") else ""
            print("[%s] %s%s" % (status, item["constant"], extra))
            if item.get("detail"):
                print("  %s" % item["detail"])
        print("共享模板修订：%s" % (revision or "未提交（工作区）"))
        print(summary["hint"])
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()

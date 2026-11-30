#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""同步检查：确保 prompts.py 与 NL2SQLParser.java 中的提示词常量逐字一致。

每次 Java 端提示词更新后运行一次：

    python check_prompt_sync.py

- 从 NL2SQLParser.java 提取 DECOMPOSE_NECESSITY_INSTRUCTION /
  QUERY_DECOMPOSE_INSTRUCTION 常量（含 \\n、\\" 等转义解码后的最终字符串值）；
- 与 prompts.py 中同名常量做逐字比较；
- 输出对比结果与 NL2SQLParser.java 最近一次 git 修订号；
- 存在漂移时退出码为 1（--json 可输出机器可读结果）。

INTENT_ANALYSIS_INSTRUCTION / REQUIREMENT_COVERAGE_INSTRUCTION 是尚未在 Java 中
实现的"设计契约"提示词，不在对比范围内（见 README「意图识别与需求覆盖」）。
"""

from __future__ import print_function

import argparse
import json
import re
import subprocess
import sys

from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
REPO_ROOT = BASE_DIR.parents[1]
JAVA_PARSER = REPO_ROOT / "chat" / "server" / "src" / "main" / "java" / \
    "com" / "tencent" / "supersonic" / "chat" / "server" / "parser" / "NL2SQLParser.java"

# 需要与 Java 侧同步的常量名
SYNCED_CONSTANTS = ("DECOMPOSE_NECESSITY_INSTRUCTION", "QUERY_DECOMPOSE_INSTRUCTION")

_STRING_LITERAL = re.compile(r'"((?:[^"\\]|\\.)*)"')
_ESCAPES = {"\\n": "\n", "\\t": "\t", "\\r": "\r", '\\"': '"', "\\\\": "\\", "\\'": "'"}


def _unescape_java(text):
    """将 Java 字符串字面量中的常见转义还原为真实字符。"""
    out = []
    index = 0
    while index < len(text):
        if text[index] == "\\" and index + 1 < len(text):
            seq = text[index:index + 2]
            out.append(_ESCAPES.get(seq, seq))
            index += 2
        else:
            out.append(text[index])
            index += 1
    return "".join(out)


def extract_java_constant(java_path, constant_name):
    """提取形如

        private static final String CONST = ""
                + "..." + "..." + "...";

    的拼接字符串常量，返回解码后的最终字符串值；未找到返回 None。"""
    source = java_path.read_text(encoding="utf-8")
    marker = "String %s =" % constant_name
    index = source.find(marker)
    if index == -1:
        return None
    statement_start = index + len(marker)
    statement_end = source.find(";", statement_start)
    if statement_end == -1:
        return None
    statement = source[statement_start:statement_end]
    literals = _STRING_LITERAL.findall(statement)
    return _unescape_java("".join(literals))


def quoted(text):
    """带引号的展示形式，便于人工对比。"""
    return json.dumps(text, ensure_ascii=False)


def check_sync(java_path=JAVA_PARSER, python_module="prompts"):
    """返回 (ok, report)；report 为逐常量对比结果。"""
    results = []
    ok = True
    try:
        python_module_obj = __import__(python_module)
    except ImportError as exc:
        return False, [{"constant": "<module>",
                        "status": "error",
                        "detail": "无法导入 %s：%s" % (python_module, exc)}]
    for constant in SYNCED_CONSTANTS:
        java_value = extract_java_constant(java_path, constant)
        python_value = getattr(python_module_obj, constant, None)
        if java_value is None:
            results.append({"constant": constant, "status": "missing_in_java",
                            "detail": "NL2SQLParser.java 中未找到常量声明"})
            ok = False
        elif python_value is None:
            results.append({"constant": constant, "status": "missing_in_python",
                            "detail": "prompts.py 中未找到常量"})
            ok = False
        elif java_value == python_value:
            results.append({"constant": constant, "status": "ok"})
        else:
            ok = False
            results.append({
                "constant": constant,
                "status": "drift",
                "java": quoted(java_value),
                "python": quoted(python_value),
            })
    return ok, results


def java_revision(java_path=JAVA_PARSER):
    """NL2SQLParser.java 最近一次 git 修订（用于结果追溯）。"""
    try:
        output = subprocess.check_output(
            ["git", "log", "-1", "--format=%h %ad", "--date=short", "--",
             str(java_path)],
            cwd=str(REPO_ROOT), stderr=subprocess.DEVNULL, text=True).strip()
        return output or None
    except (OSError, subprocess.SubprocessError):
        return None


def main():
    parser = argparse.ArgumentParser(description="prompts.py 与 NL2SQLParser.java 提示词同步检查")
    parser.add_argument("--json", action="store_true", help="输出机器可读 JSON")
    parser.add_argument("--java", default=str(JAVA_PARSER), help="NL2SQLParser.java 路径")
    parser.add_argument("--module", default="prompts", help="Python 常量模块名（默认 prompts）")
    args = parser.parse_args()

    ok, results = check_sync(Path(args.java), args.module)
    revision = java_revision(Path(args.java))
    summary = {
        "ok": ok,
        "constants": results,
        "javaParserRevision": revision,
        "hint": "提示词已漂移：请将 NL2SQLParser.java 中的最新常量复制到 prompts.py，"
                "并复核冻结案例的标注与预期是否仍成立。" if not ok else
                "提示词与线上 Java 常量一致。",
    }
    if args.json:
        print(json.dumps(summary, ensure_ascii=False, indent=2))
    else:
        for item in results:
            status = "OK" if item["status"] == "ok" else item["status"].upper()
            print("[%s] %s" % (status, item["constant"]))
            if item["status"] == "drift":
                print("  Java : %s" % item["java"])
                print("  Py   : %s" % item["python"])
            elif item["status"] not in ("ok",):
                print("  %s" % item["detail"])
        print("NL2SQLParser.java 修订：%s" % (revision or "未知（非 git 仓库或已删除）"))
        print(summary["hint"])
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()

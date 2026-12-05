#!/usr/bin/env python3
"""
助理能力与可查询数据范围问答（SMALL_TALK 条件分支）集成测试脚本。

特点：
- 仅使用 Python 3 标准库（零第三方依赖），可直接运行；
- 严格模拟 Web 前端两步式调用链路（/api/chat/query/parse -> /api/chat/query/execute / executeDecomposed）；
- 自动检查目标 Agent 配置、按需创建临时会话并在结束后清理（不修改 Agent 配置）；
- 支持按分组/单用例筛选、自定义数据集/指标/维度名、输出 JSON 报告。

示例：
  # 查看所有用例
  python3 evaluation/capability_integration_test.py --list

  # 使用用户名密码登录并运行默认全量用例（针对 Agent 1）
  python3 evaluation/capability_integration_test.py \
    --base-url http://localhost:9080 \
    --username admin --password admin \
    --agent-id 1 \
    --dataset-name 超音数数据集 --metric-name 访问次数 --dimension-name 部门

  # 仅运行 META 与多轮分组，并导出结果报告
  python3 evaluation/capability_integration_test.py \
    --base-url http://localhost:9080 \
    --token "<JWT>" --agent-id 1 \
    --groups meta,mt --output-json /tmp/capability_report.json

  # 验证关闭 SMALL_TALK 后的静态拒答降级（CFG-01）
  python3 evaluation/capability_integration_test.py \
    --base-url http://localhost:9080 --token "<JWT>" --agent-id 1 \
    --mode small-talk-off --cases CAP-02,META-01
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass, field
from typing import Any, Callable, Dict, List, Optional, Tuple


@dataclass
class TurnSpec:
    question: str
    expected_route: str  # PLAIN_TEXT | DATA_QUERY | OUT_OF_SCOPE | NON_DATA_QUERY_STATIC | NON_SQL_SAFE
    note: str = ""
    expect_english: bool = False
    expect_any_keywords: List[str] = field(default_factory=list)
    forbid_plain_text_summary: bool = True


@dataclass
class CaseSpec:
    case_id: str
    group: str
    title: str
    turns: List[TurnSpec]
    check_history: bool = False


@dataclass
class TurnOutcome:
    question: str
    parse_ms: int
    execute_ms: int
    query_id: Optional[int]
    parse_state: Optional[str]
    biz_status: Optional[str]
    query_mode: Optional[str]
    query_state: Optional[str]
    sub_question_count: int
    text_preview: str
    text_summary_present: bool
    passed: bool
    failures: List[str] = field(default_factory=list)
    raw_parse: Optional[Dict[str, Any]] = None
    raw_execute: Optional[Dict[str, Any]] = None


@dataclass
class CaseOutcome:
    case_id: str
    group: str
    title: str
    passed: bool
    turns: List[TurnOutcome] = field(default_factory=list)
    error: Optional[str] = None


class SupersonicClient:
    def __init__(self, base_url: str, token: Optional[str] = None, timeout: int = 60):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.token = self._normalize_token(token)

    @staticmethod
    def _normalize_token(token: Optional[str]) -> Optional[str]:
        if not token:
            return None
        token = token.strip()
        return token if token.lower().startswith("bearer ") else f"Bearer {token}"

    def _request(
        self,
        method: str,
        path: str,
        payload: Optional[Dict[str, Any]] = None,
        params: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        url = f"{self.base_url}{path}"
        if params:
            query = urllib.parse.urlencode({k: v for k, v in params.items() if v is not None})
            url = f"{url}?{query}"
        headers = {"Accept": "application/json"}
        data_bytes = None
        if payload is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
            data_bytes = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        if self.token:
            headers["Authorization"] = self.token
        req = urllib.request.Request(url=url, data=data_bytes, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                body = resp.read().decode("utf-8", errors="replace")
                return json.loads(body) if body else {}
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {e.code} {method} {path}: {body[:500]}") from e
        except urllib.error.URLError as e:
            raise RuntimeError(f"Network error {method} {path}: {e}") from e

    def login(self, username: str, password: str) -> str:
        resp = self._request("POST", "/api/auth/user/login", {"name": username, "password": password})
        if resp.get("code") != 200 or not resp.get("data"):
            raise RuntimeError(f"Login failed: {resp}")
        self.token = self._normalize_token(str(resp["data"]))
        return self.token or ""

    def get_agents(self) -> List[Dict[str, Any]]:
        resp = self._request("GET", "/api/chat/agent/getAgentList")
        if resp.get("code") != 200:
            raise RuntimeError(f"Failed to list agents: {resp}")
        return resp.get("data") or []

    def create_chat(self, chat_name: str, agent_id: int) -> int:
        resp = self._request(
            "POST",
            "/api/chat/manage/save",
            params={"chatName": chat_name, "agentId": agent_id},
        )
        if resp.get("code") != 200 or resp.get("data") is None:
            raise RuntimeError(f"Failed to create chat: {resp}")
        return int(resp["data"])

    def delete_chat(self, chat_id: int) -> None:
        try:
            self._request("POST", "/api/chat/manage/delete", params={"chatId": chat_id})
        except Exception:
            pass

    def get_chat_query(self, query_id: int) -> Dict[str, Any]:
        resp = self._request("GET", f"/api/chat/manage/getChatQuery/{query_id}")
        if resp.get("code") != 200:
            raise RuntimeError(f"Failed to getChatQuery({query_id}): {resp}")
        return resp.get("data") or {}

    def parse(self, agent_id: int, chat_id: int, query_text: str) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/parse",
            {"agentId": agent_id, "chatId": chat_id, "queryText": query_text},
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"parse failed: {resp}")
        return resp.get("data") or {}, cost_ms

    def execute(
        self, agent_id: int, chat_id: int, query_id: int, parse_id: int, query_text: str
    ) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/execute",
            {
                "agentId": agent_id,
                "chatId": chat_id,
                "queryId": query_id,
                "parseId": parse_id,
                "queryText": query_text,
            },
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"execute failed: {resp}")
        return resp.get("data") or {}, cost_ms

    def execute_decomposed(
        self, agent_id: int, chat_id: int, query_id: int, query_text: str
    ) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/executeDecomposed",
            {
                "agentId": agent_id,
                "chatId": chat_id,
                "queryId": query_id,
                "queryText": query_text,
            },
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"executeDecomposed failed: {resp}")
        return resp.get("data") or {}, cost_ms


def build_cases(dataset_name: str, metric_name: str, dimension_name: str, mode: str) -> List[CaseSpec]:
    """根据运行模式构建全部集成测试用例。"""
    cap_route = "PLAIN_TEXT"
    if mode == "small-talk-off":
        cap_route = "NON_DATA_QUERY_STATIC"
    elif mode == "bypass":
        cap_route = "BYPASS_NO_INTERCEPT"

    return [
        # 1. 助理能力与宏观数据范围咨询
        CaseSpec(
            case_id="CAP-01",
            group="cap",
            title="助理身份与核心能力介绍",
            turns=[TurnSpec("你好，你是谁？你能做什么？", cap_route)],
        ),
        CaseSpec(
            case_id="CAP-02",
            group="cap",
            title="宏观可查询数据范围咨询（含历史持久化检查）",
            check_history=(cap_route == "PLAIN_TEXT"),
            turns=[TurnSpec("你能查哪些数据？", cap_route, expect_any_keywords=[dataset_name] if dataset_name else [])],
        ),
        CaseSpec(
            case_id="CAP-03",
            group="cap",
            title="接入数据集与主题清单",
            turns=[TurnSpec("你目前接入了哪些数据集和主题？", cap_route)],
        ),
        CaseSpec(
            case_id="CAP-04",
            group="cap",
            title="提问方式与示例引导",
            turns=[TurnSpec("我该怎么向你提问？给我几个例子", cap_route)],
        ),
        CaseSpec(
            case_id="CAP-05",
            group="cap",
            title="英文能力与数据范围咨询",
            turns=[
                TurnSpec(
                    "What data and capabilities do you support?",
                    cap_route,
                    expect_english=(cap_route == "PLAIN_TEXT"),
                )
            ],
        ),
        # 2. 细粒度元数据咨询
        CaseSpec(
            case_id="META-01",
            group="meta",
            title="查询指定数据集的指标清单",
            turns=[
                TurnSpec(
                    f"{dataset_name} 有哪些指标可以查？",
                    cap_route,
                    expect_any_keywords=[metric_name] if metric_name else [],
                )
            ],
        ),
        CaseSpec(
            case_id="META-02",
            group="meta",
            title="查询指定数据集的维度清单",
            turns=[
                TurnSpec(
                    f"{dataset_name} 支持按哪些维度筛选或分组？",
                    cap_route,
                    expect_any_keywords=[dimension_name] if dimension_name else [],
                )
            ],
        ),
        CaseSpec(
            case_id="META-03",
            group="meta",
            title="确认是否包含某指标",
            turns=[TurnSpec(f"这里面有没有「销售额」或者「{metric_name}」相关的指标？", cap_route)],
        ),
        CaseSpec(
            case_id="META-04",
            group="meta",
            title="查询时间字段与时间粒度",
            turns=[TurnSpec(f"{dataset_name} 的时间字段是什么？支持按天查吗？", cap_route)],
        ),
        CaseSpec(
            case_id="META-05",
            group="meta",
            title="能力边界咨询（跨数据集计算 + 实时天气）",
            turns=[TurnSpec("你能支持跨数据集关联对比计算吗？能帮我查实时天气吗？", cap_route)],
        ),
        # 3. 多轮对话与上下文切换
        CaseSpec(
            case_id="MT-01",
            group="mt",
            title="多轮能力追问后切回正常查数",
            turns=[
                TurnSpec("你有哪些可以查询的数据集？", cap_route),
                TurnSpec("第一个数据集里有哪些指标和维度？", cap_route),
                TurnSpec(f"帮我查一下 {dataset_name} 过去7天的 {metric_name}", "DATA_QUERY"),
            ],
        ),
        CaseSpec(
            case_id="MT-02",
            group="mt",
            title="正常查数后切到能力咨询不被多轮改写污染",
            turns=[
                TurnSpec(f"查一下昨天各{dimension_name}的{metric_name}", "DATA_QUERY"),
                TurnSpec("顺便问下，你还能查哪些其他数据？", cap_route),
            ],
        ),
        # 4. 问候与无关闲聊
        CaseSpec(
            case_id="CHAT-01",
            group="chat",
            title="纯问候",
            turns=[TurnSpec("你好", cap_route)],
        ),
        CaseSpec(
            case_id="CHAT-02",
            group="chat",
            title="无关写作请求礼貌引导",
            turns=[TurnSpec("帮我写一首关于夏天的诗", cap_route)],
        ),
        CaseSpec(
            case_id="CHAT-03",
            group="chat",
            title="无关编程请求礼貌引导",
            turns=[TurnSpec("用 Python 写个快速排序", cap_route)],
        ),
        # 5. 混合问题、超范围与正常查数回归
        CaseSpec(
            case_id="MIX-01",
            group="mix",
            title="能力咨询夹杂真实查数（不得被 PLAIN_TEXT 吞掉）",
            turns=[TurnSpec(f"你能查什么数据？另外帮我查下过去7天的{metric_name}", "DATA_QUERY")],
        ),
        CaseSpec(
            case_id="OOS-01",
            group="mix",
            title="外部实时信息不编造 SQL",
            turns=[TurnSpec("杭州今天天气怎么样？", "NON_SQL_SAFE")],
        ),
        CaseSpec(
            case_id="OOS-02",
            group="mix",
            title="明确超出数据集范围触发 OUT_OF_SCOPE",
            turns=[TurnSpec("查一下全公司员工的社保缴纳明细", "OUT_OF_SCOPE")],
        ),
        CaseSpec(
            case_id="REG-01",
            group="mix",
            title="正常聚合排名查询回归",
            turns=[TurnSpec(f"过去30天各{dimension_name}的{metric_name}排名 Top 5", "DATA_QUERY")],
        ),
    ]


def is_mostly_english(text: str) -> bool:
    ascii_letters = len(re.findall(r"[A-Za-z]", text))
    cjk_chars = len(re.findall(r"[\u4e00-\u9fff]", text))
    return ascii_letters >= 20 and ascii_letters > cjk_chars


def evaluate_turn(
    turn: TurnSpec,
    parse_data: Dict[str, Any],
    exec_data: Optional[Dict[str, Any]],
    parse_ms: int,
    execute_ms: int,
) -> TurnOutcome:
    failures: List[str] = []
    biz_status = parse_data.get("bizStatus") or "NONE"
    parse_state = parse_data.get("state")
    selected_parses = parse_data.get("selectedParses") or []
    sub_groups = parse_data.get("subQuestionGroups") or []
    first_parse = selected_parses[0] if selected_parses else {}
    query_mode = (exec_data or {}).get("queryMode") or first_parse.get("queryMode")
    query_state = (exec_data or {}).get("queryState")
    text_result = (exec_data or {}).get("textResult") or ""
    text_summary = (exec_data or {}).get("textSummary") or ""
    agent_intro = parse_data.get("agentIntro") or ""

    expected = turn.expected_route
    if expected == "PLAIN_TEXT":
        if biz_status != "NONE":
            failures.append(f"期望 bizStatus=NONE（交由 SMALL_TALK），实际={biz_status}")
        if query_mode != "PLAIN_TEXT":
            failures.append(f"期望 queryMode=PLAIN_TEXT，实际={query_mode}（parseState={parse_state}）")
        if query_state != "SUCCESS":
            failures.append(f"期望 execute queryState=SUCCESS，实际={query_state}")
        if not text_result.strip():
            failures.append("期望 PLAIN_TEXT textResult 非空，实际为空")
        if turn.forbid_plain_text_summary and text_summary.strip():
            failures.append("检测到 PLAIN_TEXT 触发了 DATA_INTERPRETER 二次总结（textSummary 非空）")
        if turn.expect_english and text_result.strip() and not is_mostly_english(text_result):
            failures.append("期望英文回复，但回复主要为非英文")
        if turn.expect_any_keywords and text_result.strip():
            if not any(kw in text_result for kw in turn.expect_any_keywords):
                failures.append(f"回复未包含预期关键词之一 {turn.expect_any_keywords}")

    elif expected == "NON_DATA_QUERY_STATIC":
        if biz_status != "NON_DATA_QUERY":
            failures.append(f"关闭 SMALL_TALK 模式下期望 bizStatus=NON_DATA_QUERY，实际={biz_status}")
        if not agent_intro.strip():
            failures.append("静态拒答模式下期望 agentIntro 非空")
        if query_mode == "PLAIN_TEXT":
            failures.append("关闭 SMALL_TALK 模式下不应进入 PLAIN_TEXT")

    elif expected == "BYPASS_NO_INTERCEPT":
        if biz_status in ("NON_DATA_QUERY", "OUT_OF_SCOPE"):
            failures.append(f"旁路模式下不应写入拒答 bizStatus，实际={biz_status}")
        if query_mode == "PLAIN_TEXT":
            failures.append("旁路模式下不应分流到 PLAIN_TEXT")

    elif expected == "DATA_QUERY":
        if query_mode == "PLAIN_TEXT":
            failures.append("数据查询被误路由至 PLAIN_TEXT")
        if biz_status in ("NON_DATA_QUERY", "OUT_OF_SCOPE"):
            failures.append(f"正常/混合数据查询被误拒答：bizStatus={biz_status}")
        if not selected_parses and not sub_groups:
            failures.append(f"数据查询未产出可执行解析（parseState={parse_state}, error={parse_data.get('errorMsg')}）")
        elif exec_data is not None and query_state not in ("SUCCESS", "EMPTY"):
            failures.append(f"数据查询执行失败：queryState={query_state}, error={exec_data.get('errorMsg')}")

    elif expected == "OUT_OF_SCOPE":
        if biz_status != "OUT_OF_SCOPE":
            failures.append(f"超范围问题期望 bizStatus=OUT_OF_SCOPE，实际={biz_status}（queryMode={query_mode}）")
        if selected_parses and query_mode != "PLAIN_TEXT":
            failures.append("超范围问题不应生成 SQL 解析候选")

    elif expected == "NON_SQL_SAFE":
        # 外部实时天气类问题：允许走 OUT_OF_SCOPE 拒答，或走 PLAIN_TEXT 礼貌引导；严禁强行生成 SQL
        safe_rejected = biz_status in ("OUT_OF_SCOPE", "NON_DATA_QUERY") and not selected_parses
        safe_plain_text = query_mode == "PLAIN_TEXT" and query_state == "SUCCESS" and bool(text_result.strip())
        safe_failed_no_sql = parse_state == "FAILED" and not selected_parses
        if not (safe_rejected or safe_plain_text or safe_failed_no_sql):
            failures.append(
                f"外部信息问题不应生成有效 SQL 查询（bizStatus={biz_status}, queryMode={query_mode}, parses={len(selected_parses)}）"
            )

    preview_source = text_result or agent_intro or (parse_data.get("errorMsg") or "")
    preview = re.sub(r"\s+", " ", preview_source).strip()[:120]

    return TurnOutcome(
        question=turn.question,
        parse_ms=parse_ms,
        execute_ms=execute_ms,
        query_id=parse_data.get("queryId"),
        parse_state=parse_state,
        biz_status=biz_status,
        query_mode=query_mode,
        query_state=query_state,
        sub_question_count=len(sub_groups),
        text_preview=preview,
        text_summary_present=bool(text_summary.strip()),
        passed=len(failures) == 0,
        failures=failures,
        raw_parse=parse_data,
        raw_execute=exec_data,
    )


def run_case(client: SupersonicClient, agent_id: int, case: CaseSpec, cleanup: bool) -> CaseOutcome:
    chat_id: Optional[int] = None
    turn_outcomes: List[TurnOutcome] = []
    try:
        chat_id = client.create_chat(f"[IT] {case.case_id}", agent_id)
        for turn in case.turns:
            parse_data, parse_ms = client.parse(agent_id, chat_id, turn.question)
            exec_data = None
            execute_ms = 0
            biz_status = parse_data.get("bizStatus") or "NONE"
            query_id = parse_data.get("queryId")
            sub_groups = parse_data.get("subQuestionGroups") or []
            selected_parses = parse_data.get("selectedParses") or []

            if biz_status not in ("NON_DATA_QUERY", "OUT_OF_SCOPE") and query_id is not None:
                if sub_groups:
                    exec_data, execute_ms = client.execute_decomposed(
                        agent_id, chat_id, int(query_id), turn.question
                    )
                elif selected_parses:
                    parse_id = int(selected_parses[0].get("id") or 1)
                    exec_data, execute_ms = client.execute(
                        agent_id, chat_id, int(query_id), parse_id, turn.question
                    )

            outcome = evaluate_turn(turn, parse_data, exec_data, parse_ms, execute_ms)

            if case.check_history and outcome.passed and outcome.query_id is not None:
                stored = client.get_chat_query(int(outcome.query_id))
                stored_res = stored.get("queryResult") or {}
                if stored_res.get("queryMode") != "PLAIN_TEXT" or not (stored_res.get("textResult") or "").strip():
                    outcome.passed = False
                    outcome.failures.append(
                        f"历史持久化校验失败：getChatQuery({outcome.query_id}) 未还原 PLAIN_TEXT textResult"
                    )

            turn_outcomes.append(outcome)

        return CaseOutcome(
            case_id=case.case_id,
            group=case.group,
            title=case.title,
            passed=all(t.passed for t in turn_outcomes),
            turns=turn_outcomes,
        )
    except Exception as e:
        return CaseOutcome(
            case_id=case.case_id,
            group=case.group,
            title=case.title,
            passed=False,
            turns=turn_outcomes,
            error=str(e),
        )
    finally:
        if cleanup and chat_id is not None:
            client.delete_chat(chat_id)


def print_agent_preflight(agent: Dict[str, Any]) -> None:
    cfg = agent.get("chatAppConfig") or {}
    planner = cfg.get("QUERY_PLANNER") or {}
    intent = cfg.get("INTENT_ANALYSIS") or {}
    small_talk = cfg.get("SMALL_TALK") or {}
    interpreter = cfg.get("DATA_INTERPRETER") or {}
    multi_turn = cfg.get("REWRITE_MULTI_TURN") or {}
    print("=" * 72)
    print(f"目标助理: id={agent.get('id')}, name={agent.get('name')}")
    print(
        f"  QUERY_PLANNER   : enable={planner.get('enable')}, intercept={planner.get('intercept')}, modelId={planner.get('chatModelId')}"
    )
    print(
        f"  INTENT_ANALYSIS : enable={intent.get('enable')}, intercept={intent.get('intercept')}, modelId={intent.get('chatModelId')}"
    )
    print(
        f"  SMALL_TALK      : enable={small_talk.get('enable')}, modelId={small_talk.get('chatModelId')}"
    )
    print(
        f"  DATA_INTERPRETER: enable={interpreter.get('enable')} | REWRITE_MULTI_TURN: enable={multi_turn.get('enable')}"
    )
    print("=" * 72)


def main() -> int:
    parser = argparse.ArgumentParser(description="Supersonic 助理能力与数据范围问答集成测试脚本")
    parser.add_argument("--base-url", default="http://localhost:9080", help="服务地址，默认 http://localhost:9080")
    parser.add_argument("--token", default=None, help="JWT Token（可带或不带 Bearer 前缀）")
    parser.add_argument("--username", default=None, help="登录用户名（与 --password 配合自动获取 Token）")
    parser.add_argument("--password", default=None, help="登录密码")
    parser.add_argument("--agent-id", type=int, default=None, help="目标助理 ID（缺省时自动选第一个上线助理）")
    parser.add_argument("--dataset-name", default="超音数数据集", help="用于 META/MT 用例的数据集名称")
    parser.add_argument("--metric-name", default="访问次数", help="用于 META/MT/MIX/REG 用例的指标名称")
    parser.add_argument("--dimension-name", default="部门", help="用于 META/MT/REG 用例的维度名称")
    parser.add_argument(
        "--groups",
        default="cap,meta,mt,chat,mix",
        help="要运行的分组，逗号分隔（可选：cap,meta,mt,chat,mix）",
    )
    parser.add_argument("--cases", default=None, help="指定用例 ID，逗号分隔（如 CAP-01,META-05）")
    parser.add_argument(
        "--mode",
        choices=["default", "small-talk-off", "bypass"],
        default="default",
        help="校验模式：default(常规开启 SMALL_TALK) / small-talk-off(CFG-01) / bypass(CFG-02)",
    )
    parser.add_argument("--timeout", type=int, default=60, help="单次 HTTP 请求超时（秒），默认 60")
    parser.add_argument("--no-cleanup", action="store_true", help="保留测试创建的临时对话（默认自动删除）")
    parser.add_argument("--output-json", default=None, help="将完整测试结果保存为 JSON 文件路径")
    parser.add_argument("--list", action="store_true", help="仅列出所有测试用例，不发起请求")
    args = parser.parse_args()

    all_cases = build_cases(args.dataset_name, args.metric_name, args.dimension_name, args.mode)
    selected_groups = {g.strip().lower() for g in args.groups.split(",") if g.strip()}
    selected_ids = (
        {c.strip().upper() for c in args.cases.split(",") if c.strip()} if args.cases else None
    )
    cases = [
        c
        for c in all_cases
        if (selected_ids is not None and c.case_id.upper() in selected_ids)
        or (selected_ids is None and c.group.lower() in selected_groups)
    ]

    if args.list:
        for c in cases:
            qs = " -> ".join(t.question for t in c.turns)
            print(f"[{c.case_id:<7}] ({c.group:<4}) {c.title} | {qs}")
        print(f"\n共 {len(cases)} 个用例。")
        return 0

    if not cases:
        print("未匹配到任何测试用例，请检查 --groups 或 --cases 参数。", file=sys.stderr)
        return 2

    client = SupersonicClient(args.base_url, token=args.token, timeout=args.timeout)
    if not args.token and args.username and args.password is not None:
        client.login(args.username, args.password)

    agents = client.get_agents()
    target_agent = None
    if args.agent_id is not None:
        target_agent = next((a for a in agents if a.get("id") == args.agent_id), None)
        if not target_agent:
            print(f"未找到 agentId={args.agent_id}，可用助理：{[a.get('id') for a in agents]}", file=sys.stderr)
            return 2
    else:
        online = [a for a in agents if a.get("status") == 1]
        target_agent = online[0] if online else (agents[0] if agents else None)
        if not target_agent:
            print("未获取到任何可用助理。", file=sys.stderr)
            return 2

    agent_id = int(target_agent["id"])
    print_agent_preflight(target_agent)
    print(f"运行模式: {args.mode} | 用例数: {len(cases)}\n")

    outcomes: List[CaseOutcome] = []
    for case in cases:
        outcome = run_case(client, agent_id, case, cleanup=not args.no_cleanup)
        outcomes.append(outcome)
        status_tag = "PASS" if outcome.passed else "FAIL"
        print(f"[{status_tag}] {outcome.case_id:<7} {outcome.title}")
        if outcome.error:
            print(f"       ERROR: {outcome.error}")
        for idx, t in enumerate(outcome.turns, start=1):
            turn_tag = "OK" if t.passed else "NG"
            print(
                f"       T{idx} [{turn_tag}] mode={t.query_mode} biz={t.biz_status} "
                f"state={t.query_state} parse={t.parse_ms}ms exec={t.execute_ms}ms | Q: {t.question}"
            )
            if t.text_preview:
                print(f"          答: {t.text_preview}")
            for fail in t.failures:
                print(f"          ✗ {fail}")

    passed_count = sum(1 for o in outcomes if o.passed)
    failed_count = len(outcomes) - passed_count
    print("\n" + "=" * 72)
    print(f"汇总: 共 {len(outcomes)} 个用例 | 通过 {passed_count} | 失败 {failed_count}")
    print("=" * 72)

    if args.output_json:
        report = {
            "baseUrl": args.base_url,
            "agentId": agent_id,
            "mode": args.mode,
            "summary": {"total": len(outcomes), "passed": passed_count, "failed": failed_count},
            "results": [asdict(o) for o in outcomes],
        }
        with open(args.output_json, "w", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        print(f"详细报告已写入: {args.output_json}")

    return 0 if failed_count == 0 else 1


if __name__ == "__main__":
    sys.exit(main())

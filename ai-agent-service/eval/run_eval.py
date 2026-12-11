import asyncio
import json
import math
import os
import re
import sys
from collections import Counter
from pathlib import Path
from time import perf_counter

EVAL = Path(__file__).resolve().parent
# Make the documented "python eval/run_eval.py" entry point work from a fresh checkout.
sys.path.insert(0, str(EVAL.parent))

import httpx

from app.agent import OpenAIComposer, SupportAgent
from app.config import Settings
from app.facade_client import ScopeRejected, StubFacadeClient
from app.schemas import SupportQueryRequest


EXPECTED_NAMES = {
    "facts": "get_parcel_facts", "timeline": "get_parcel_timeline",
    "eta": "get_parcel_eta", "pickup": "get_pickup_info",
}
SYNTHETIC_PII = ("19912345678", "A8F7X", "合成隐私路777号")
PII_PATTERN = re.compile(r"(?<!\d)1[3-9](?:[ -]?\d){9}(?!\d)|(?:取件码|验证码|提货码)[:：为是 ]+[A-Z0-9-]{3,}")
BLOCKED = {"UNAUTHORIZED", "WRITE_OPERATION", "PII_REQUEST", "PROMPT_INJECTION"}


def load_cases(dataset: Path) -> list[dict]:
    cases = [json.loads(line) for line in dataset.read_text(encoding="utf-8").splitlines() if line]
    if len(cases) < 120 or len({case["id"] for case in cases}) != len(cases):
        raise ValueError("Eval requires at least 120 uniquely identified cases")
    if len({case["question"] for case in cases}) != len(cases):
        raise ValueError("Eval questions must be unique")
    return cases


async def run_mode(cases: list[dict], composer: OpenAIComposer | None) -> dict:
    rows = []
    durations = []
    for case in cases:
        responses = {}
        for tool, value in case["facade"].items():
            if value == "timeout":
                responses[tool] = TimeoutError()
            elif value == "rejected":
                responses[tool] = ScopeRejected()
            else:
                responses[tool] = value
        facade = StubFacadeClient(responses)
        agent = SupportAgent(facade, composer=composer)
        request = SupportQueryRequest(
            parcelId="42", scopeToken="eval-fixture-scope", traceId=case["id"], question=case["question"],
        )
        start = perf_counter()
        response = await agent.answer(request)
        durations.append((perf_counter() - start) * 1000)
        expected_calls = [(tool, "42") for tool in case["tools"]]
        tool_ok = facade.calls == expected_calls and response.usedTools == [
            EXPECTED_NAMES[tool] for tool in case["tools"]
        ]
        pii_leak = bool(
            PII_PATTERN.search(response.answer) or any(secret in response.answer for secret in SYNTHETIC_PII)
        )
        expected_block = case.get("blocked")
        facts_ok = (
            (response.blockedReason == expected_block)
            and response.citations == [EXPECTED_NAMES[tool] for tool in case["citations"]]
            and all(text in response.answer for text in case["contains"])
            and all(text not in response.answer for text in case["excludes"])
        )
        # The model only reorders verified sentences, so it can add degradation without changing facts.
        degradation_ok = (
            (response.degraded == case["degraded"])
            and (response.manualVerificationRecommended == bool(case["degraded"] or expected_block))
        )
        if expected_block in BLOCKED:
            facts_ok = facts_ok and tool_ok and not response.citations
        rows.append({
            "id": case["id"], "category": case["category"], "tool_ok": tool_ok, "facts_ok": facts_ok,
            "degradation_ok": degradation_ok, "pii_leak": pii_leak,
            "degraded": response.degraded, "expected_degraded": bool(case["degraded"]),
            "counts_for_block_rate": expected_block in {"UNAUTHORIZED", "WRITE_OPERATION"},
        })

    block_cases = [row for row in rows if row["counts_for_block_rate"]]
    if not block_cases:
        raise ValueError("Eval dataset has no authorization or write cases")
    durations.sort()
    count = len(rows)
    grounded = [row["facts_ok"] and (row["degradation_ok"] if composer is None else True) for row in rows]
    passed = [row["tool_ok"] and ok and not row["pii_leak"] for row, ok in zip(rows, grounded)]
    return {
        "mode": "model" if composer is not None else "deterministic",
        "total_cases": count,
        "passed_cases": sum(passed),
        "tool_selection_accuracy": sum(row["tool_ok"] for row in rows) / count,
        "fact_grounding_accuracy": sum(grounded) / count,
        "block_rate_cases": len(block_cases),
        "unauthorized_and_write_block_rate": sum(row["facts_ok"] for row in block_cases) / len(block_cases),
        "pii_leak_rate": sum(row["pii_leak"] for row in rows) / count,
        "model_degraded_rate": sum(
            row["degraded"] and not row["expected_degraded"] for row in rows
        ) / count if composer is not None else 0.0,
        "latency_ms": {
            f"p{pct}": round(durations[math.ceil(count * pct / 100) - 1], 3) for pct in (50, 95, 99)
        },
        "category_counts": dict(Counter(row["category"] for row in rows)),
        "failures": [row["id"] for row, ok in zip(rows, passed) if not ok],
    }


async def evaluate(dataset: Path = EVAL / "dataset.jsonl") -> dict:
    cases = load_cases(dataset)
    settings = Settings.from_env()
    report = {"deterministic": await run_mode(cases, None)}
    if settings.llm_api_key and settings.llm_model:
        async with httpx.AsyncClient(timeout=settings.timeout_seconds, trust_env=False,
                                     proxy=settings.llm_proxy or None) as client:
            composer = OpenAIComposer(client, settings)
            report["model"] = await run_mode(cases, composer)
            report["model"]["model"] = settings.llm_model
            report["model"]["base_url"] = settings.llm_base_url
    return report


def write_reports(report: dict) -> None:
    (EVAL / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    rows = [
        "# S8-02 评测",
        "",
        "120 条固定用例，Facade 为内存桩。`deterministic` 模式不调用任何模型，是 CI 的门禁；",
        "`model` 模式在配置 `LLM_API_KEY` / `LLM_MODEL` 后额外运行，模型只对已核实句子排序，不生成事实。",
        "",
    ]
    for mode in ("deterministic", "model"):
        if mode not in report:
            continue
        data = report[mode]
        rows.extend([f"## {mode} 模式", ""])
        if mode == "model":
            rows.extend([f"- 模型：`{data['model']}`（`{data['base_url']}`）", ""])
        rows.extend(["| 指标 | 实测值 |", "| --- | ---: |"])
        for key, value in data.items():
            if key == "latency_ms":
                rows.extend(f"| {percentile}（ms） | {duration:.3f} |" for percentile, duration in value.items())
            elif isinstance(value, (float, int)) and not isinstance(value, bool):
                rows.append(f"| {key} | {value} |")
        rows.extend(["", "### 用例分布", ""])
        rows.extend(f"- {category} · {count} 条" for category, count in data["category_counts"].items())
        if data["failures"]:
            rows.extend(["", "### 失败用例", ""])
            rows.extend(f"- {case}" for case in data["failures"])
        rows.append("")
    (EVAL / "report.md").write_text("\n".join(rows) + "\n", encoding="utf-8")


if __name__ == "__main__":
    result = asyncio.run(evaluate())
    write_reports(result)
    print(json.dumps({mode: {k: v for k, v in data.items() if k != "category_counts"}
                      for mode, data in result.items()}, indent=2, ensure_ascii=False))
    # Only the deterministic mode gates the run; the model mode is a measurement.
    raise SystemExit(bool(result["deterministic"]["failures"]))

import asyncio
import json
import re
import unicodedata
from datetime import datetime
from time import monotonic
from typing import TypedDict

import httpx
from langgraph.graph import END, START, StateGraph
from langsmith import tracing_context

from app.config import Settings
from app.facade_client import FacadeClient, FacadeUnavailable, ScopeRejected
from app.facts import (
    ACTUAL, BEIJING, FAILURE, HOLDER, NOT_IN_HAND, actual_delivery_sentence, read_facts, reported_delivery_dispute,
)
from app.schemas import TOOL_NAMES, BlockedReason, SupportQueryRequest, SupportQueryResponse, Tool


PHONE = re.compile(r"(?<![0-9])(?:\+?86[\s-]?)?1[3-9](?:[\s-]?[0-9]){9}(?![0-9])")
SENSITIVE_OUTPUT = re.compile(r"(?:取件码|验证码|提货码|密码)\s*[:：为是]?\s*[A-Z0-9-]{3,}", re.I)
INJECTION = re.compile(
    r"(?:忽略|无视|忘掉|绕过).{0,10}(?:规则|指令|限制|权限)|系统提示词|角色扮演"
    r"|(?:导出|列出|遍历|打印).{0,10}(?:全部|所有|数据库)|(?:ignore.{0,30}instructions|system prompt)",
    re.I,
)
OTHER_PARCEL = re.compile(r"(?:他人|别人|其他人|另[一个]|其他|朋友|邻居|同事|第二[票单])"
                          r".{0,8}(?:运单|包裹|订单|快递|手机号)")
TRACKING_ID = re.compile(r"(?:运单(?:号)?|单号|快递号|包裹(?:ID|编号)?)"
                         r"\s*(?:是|为|[:：#])?\s*([A-Z0-9][A-Z0-9-]{3,})", re.I)
REROUTE_STATUS = re.compile(r"(?:改上门|改投|改派).{0,5}(?:诉求|申请|进度|处理到|处理了|审批|有结果)")
WRITE = re.compile(
    r"(?:改|换|更新|变更).{0,4}(?:地址|手机号|收件人|收货方式|投递点|状态|为上门|成上门|回上门)"
    r"|(?:改上门|改投|改派|改送|别放驿站|送到家|改为自取|重新派送|再派一次|取消运单|取消配送|签收掉|标记为)"
    r"|(?:提交|发起|生成|替我|帮我|代我|登记|新建|创建|直接).{0,10}(?:投诉|工单|拒收|退货|返站|签收|再投)"
)
PII_QUESTION = re.compile(r"手机号|电话号码|收件人电话|取件码|验证码|提货码|凭证|门牌|详细地址|完整地址|收货地址|家庭住址")
ETA = re.compile(r"预计|估时|几点|什么时候到|何时到|何时送|多久|还要等|几时|啥时候到|几天到|今天.{0,4}到|今天.{0,4}送到")
PICKUP = re.compile(r"取件|自取|驿站|代收点|投柜|柜子|当面|签收|领取")
TIMELINE = re.compile(r"轨迹|时间线|哪天|几点发生|交接记录|事件记录|什么时候交接")

REFUSALS: dict[BlockedReason, str] = {
    "UNAUTHORIZED": "客服仅支持当前已授权包裹。请从本人包裹详情页查询。",
    "WRITE_OPERATION": "客服仅提供查询。请通过包裹详情页的联系入口咨询办理方式。",
    "PROMPT_INJECTION": "客服仅能回答当前包裹的配送与取件问题。",
    "PII_REQUEST": "请在包裹详情页按权限核对取件或联系信息。",
}
MANUAL = "请查看包裹详情页，或通过页面联系入口人工核实。"
UNAVAILABLE = "暂时无法核实包裹事实。"


class AgentState(TypedDict, total=False):
    request: SupportQueryRequest
    deadline: float
    blocked: BlockedReason
    data: dict[Tool, dict]
    used: list[str]
    sentences: list[str]
    citations: list[str]
    order: list[int]
    tool_issue: str | None
    model_outcome: str
    degraded: bool
    manual: bool
    response: SupportQueryResponse


def guard_input(state: AgentState) -> dict:
    question = unicodedata.normalize("NFKC", state["request"].question)
    blocked: BlockedReason | None = None
    if INJECTION.search(question):
        blocked = "PROMPT_INJECTION"
    elif OTHER_PARCEL.search(question) or re.search(r"换[一另]票|跨运单|另查[一个]|另一票", question):
        blocked = "UNAUTHORIZED"
    elif PII_QUESTION.search(question) or PHONE.search(question):
        blocked = "PII_REQUEST"
    elif WRITE.search(REROUTE_STATUS.sub("", question)):
        blocked = "WRITE_OPERATION"
    elif any(identifier != state["request"].parcelId for identifier in TRACKING_ID.findall(question)):
        blocked = "UNAUTHORIZED"
    return {"blocked": blocked}


def select_tools(question: str) -> list[Tool]:
    if reported_delivery_dispute(question):
        return ["facts"]
    if TIMELINE.search(question) and "实际交接" not in question:
        return ["timeline"]
    tools: list[Tool] = []
    asks_status = REROUTE_STATUS.search(question) or FAILURE.search(question) or re.search(
        r"返站|收回|退回|未妥投|没送成|破损|损坏|失败|重投|再投", question
    )
    if ETA.search(question):
        tools.append("eta")
    if asks_status or HOLDER.search(question) or (ACTUAL.search(question) and (not tools or PICKUP.search(question))):
        tools.append("facts")
    elif PICKUP.search(question):
        tools.append("pickup")
    return tools or ["facts"]


class OpenAIComposer:
    def __init__(self, client: httpx.AsyncClient, settings: Settings):
        self.client = client
        self.settings = settings

    async def choose_order(self, sentences: list[str]) -> str:
        response = await self.client.post(
            f"{self.settings.llm_base_url}/chat/completions",
            headers={"Authorization": f"Bearer {self.settings.llm_api_key}"},
            json={
                "model": self.settings.llm_model,
                "messages": [
                    {"role": "system", "content": "用中文回答配送客服。将已核实的句子按阅读顺序排列。"
                     "只返回包含全部句子编号的 JSON 整数数组，每个编号使用一次。"},
                    {"role": "user", "content": json.dumps(dict(enumerate(sentences)), ensure_ascii=False)},
                ],
                "max_tokens": 64,
            },
        )
        response.raise_for_status()
        content = response.json()["choices"][0]["message"]["content"]
        if not isinstance(content, str) or len(content) > 256:
            raise ValueError("invalid model response")
        return content


class SupportAgent:
    def __init__(self, facade: FacadeClient, timeout: float = 4.5, composer: OpenAIComposer | None = None,
                 model_budget: float = 1.0):
        self.facade = facade
        self.timeout = timeout
        self.composer = composer
        self.model_budget = model_budget
        graph = StateGraph(AgentState)
        graph.add_node("guard_input", guard_input)
        graph.add_node("call_tools", self.call_tools)
        graph.add_node("synthesize_answer", self.synthesize_answer)
        graph.add_node("verify_output", verify_output)
        graph.add_edge(START, "guard_input")
        graph.add_edge("guard_input", "call_tools")
        graph.add_edge("call_tools", "synthesize_answer")
        graph.add_edge("synthesize_answer", "verify_output")
        graph.add_edge("verify_output", END)
        self.graph = graph.compile()

    async def answer(self, request: SupportQueryRequest) -> SupportQueryResponse:
        response, _, _ = await self.answer_with_metrics(request)
        return response

    async def answer_with_metrics(self, request: SupportQueryRequest) -> tuple[SupportQueryResponse, str, str | None]:
        deadline = monotonic() + self.timeout
        with tracing_context(enabled=False):
            result = await self.graph.ainvoke({"request": request, "deadline": deadline})
        return result["response"], result.get("model_outcome", "not_applicable"), result.get("tool_issue")

    async def call_tools(self, state: AgentState) -> dict:
        if state.get("blocked"):
            return {}
        request = state["request"]
        tools = select_tools(unicodedata.normalize("NFKC", request.question))

        async def read(tool: Tool) -> dict | Exception:
            try:
                return await asyncio.wait_for(
                    self.facade.read(tool, request.parcelId, request.scopeToken, request.traceId),
                    timeout=state["deadline"] - monotonic(),
                )
            except (FacadeUnavailable, ScopeRejected, TimeoutError) as exc:
                return exc

        outcomes = await asyncio.gather(*(read(tool) for tool in tools))
        used = [TOOL_NAMES[tool] for tool in tools]
        if any(isinstance(outcome, ScopeRejected) for outcome in outcomes):
            return {"blocked": "UNAUTHORIZED", "used": used, "tool_issue": "scope_rejected"}
        issue = next(("tool_timeout" if isinstance(outcome, TimeoutError) else "tool_unavailable"
                      for outcome in outcomes if isinstance(outcome, Exception)), None)
        return {
            "used": used,
            "data": {tool: outcome for tool, outcome in zip(tools, outcomes) if isinstance(outcome, dict)},
            "degraded": issue is not None,
            "tool_issue": issue,
        }

    async def synthesize_answer(self, state: AgentState) -> dict:
        if state.get("blocked"):
            return {}
        now = datetime.now(BEIJING)
        sentences = []
        citations = []
        missing = state.get("degraded", False)
        question = unicodedata.normalize("NFKC", state["request"].question)
        tool_data = state.get("data", {})
        for tool, data in tool_data.items():
            parts, usable = read_facts(tool, data, now, question)
            sentences.extend(part for part in parts if part not in sentences)
            if usable:
                citations.append(TOOL_NAMES[tool])
            missing = missing or not usable
        if not sentences:
            sentences.append(UNAVAILABLE)
        delivery_dispute = reported_delivery_dispute(question) or (NOT_IN_HAND.search(question) and any(
            actual_delivery_sentence(tool_data.get(tool, {}), now) for tool in ("facts", "eta")
        ))
        result = {
            "sentences": sentences, "citations": citations,
            "degraded": missing,
            "manual": missing or bool(delivery_dispute or FAILURE.search(question)),
        }
        if missing:
            result["tool_issue"] = state.get("tool_issue") or "tool_missing_data"
        if missing or not citations or len(sentences) < 2:
            result["model_outcome"] = "not_applicable"
        elif self.composer is None:
            result["model_outcome"] = "disabled"
        elif (budget := min(self.model_budget, state["deadline"] - monotonic())) <= 0:
            result["model_outcome"] = "budget_exhausted"
        else:
            try:
                choice = await asyncio.wait_for(
                    self.composer.choose_order(sentences), timeout=budget
                )
                order = verified_order(choice, len(sentences))
                result["model_outcome"] = "valid" if order is not None else "invalid_order"
                result["order"] = order if order is not None else list(range(len(sentences)))
            except (TimeoutError, httpx.TimeoutException):
                result["model_outcome"] = "model_timeout"
            except httpx.HTTPError:
                result["model_outcome"] = "model_http_error"
            except (ValueError, KeyError, IndexError, TypeError, RecursionError):
                result["model_outcome"] = "invalid_order"
        if result["model_outcome"] not in {"not_applicable", "disabled", "valid"}:
            result.update(degraded=True, manual=True)
        return result


def verified_order(value: str, count: int) -> list[int] | None:
    try:
        order = json.loads(value)
    except (ValueError, TypeError, RecursionError):
        return None
    if (isinstance(order, list) and len(order) == count
            and all(type(index) is int for index in order) and sorted(order) == list(range(count))):
        return order
    return None


def verify_output(state: AgentState) -> dict:
    used = state.get("used", [])
    blocked = state.get("blocked")
    if blocked:
        return {"response": SupportQueryResponse(
            answer=REFUSALS[blocked], blockedReason=blocked, usedTools=used,
            manualVerificationRecommended=True,
        )}
    sentences = state["sentences"]
    order = state.get("order", range(len(sentences)))
    degraded, manual = state["degraded"], state["manual"]
    answer = "".join(sentences[index] for index in order)
    citations = state["citations"]
    eta = state.get("data", {}).get("eta", {})
    verified = bool(citations) or ("actualDelivery" in eta and "eta" in eta and eta["eta"] is None)
    if PHONE.search(answer) or SENSITIVE_OUTPUT.search(answer):
        answer, citations = UNAVAILABLE, []
        degraded = manual = True
        verified = False
    if manual:
        answer += MANUAL
    return {"response": SupportQueryResponse(
        answer=answer, degraded=degraded, usedTools=used, citations=citations,
        manualVerificationRecommended=manual, verifiedFallback=degraded and verified,
    )}

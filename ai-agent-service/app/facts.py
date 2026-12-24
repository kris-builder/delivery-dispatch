import re
from datetime import datetime, timedelta, timezone

from app.schemas import Tool


BEIJING = timezone(timedelta(hours=8))
ACTUAL = re.compile(r"实际交接|怎么交接|怎么给|送达|签收|当面|投柜|柜子|放柜|谁接的|交给谁")
REPORTED_DELIVERY = re.compile(
    r"(?:已(?:经)?|(?:显示|写着|说是|标记为)(?:包裹|快递|这票|该件|为|是|\s|[:：]){0,4})"
    r"(?:交接|送达|签收|妥投|投柜|领取)"
    r"|(?<!没)(?<!未)(?<!没有)(?:交接|送达|签收|妥投|投柜|领取)了"
)
NOT_IN_HAND = re.compile(
    r"(?:没(?:有)?(?:收到|拿到|领到|见到|找到)|未收到|找不到)"
    r"(?!\s*(?:(?:签收|交接|送达|投柜|取件|派送)(?:的)?\s*)?(?:通知|短信|提醒|时间|记录|入口))"
    r"|(?:手(?:里|上)|柜(?:子)?里)(?:怎么|还是|却)?(?:没(?:有)?|是空的)"
)
HOLDER = re.compile(r"谁.{0,4}保管|谁拿着|在谁手|保管方")
FAILURE = re.compile(
    r"(?:为什么|为啥|怎么).{0,8}(?:未妥投|失败|没送成|没送到)"
    r"|(?:未妥投|失败|没送成).{0,5}(?:原因|为什么|怎么回事)"
)
HOLDERS = {
    "NETWORK": "网点",
    "WORKER": "配送作业人员",
    "PICKUP_STATION": "驿站",
    "RECIPIENT": "收件人",
    "UPSTREAM": "上游退回渠道",
    "TRANSFER_DRIVER": "转运司机",
}
FAILURE_REASONS = {
    "RECIPIENT_UNREACHABLE": "本次派送未联系上收件人",
    "ACCESS_BLOCKED": "本次派送现场通行受阻",
}
STAGES = {
    "EXPECTED": "包裹待网点入站。",
    "QUARANTINED": "网点正在核实异常件。",
    "IN_STATION": "包裹在网点。",
    "INBOUND_RECEIVED": "网点已入站。",
    "COURIER_PICKED_UP": "配送员已领件。",
    "COURIER_LOAD_RETURNED": "配送员已回库。",
    "IN_TRANSFER": "包裹正在转运。",
    "STATION_TRANSFER_SENT": "包裹已发往驿站。",
    "AT_PICKUP_STATION": "驿站已接收包裹，请在页面确认是否备好。",
    "PENDING_STATION_RETURN": "本次未妥投，待实际返站交接。",
    "STATION_RETURNED": "网点已实际收回包裹。",
    "RETURNED_UPSTREAM": "包裹已交给退回渠道。",
    "DELIVERED_TO_RECIPIENT": "履约记录显示包裹已送达。",
    "INBOUND": "包裹已入库。",
    "AT_STATION": "包裹在网点。",
    "OUT_FOR_DELIVERY": "包裹正在派送。",
    "DELIVERED": "履约记录显示包裹已送达。",
    "STATION_ARRIVED": "驿站已接收包裹，请先在页面确认是否备好，再前往取件。",
    "STATION_PICKUP_READY": "驿站已备好待取，请按页面指引核对取件信息。",
    "STATION_PICKED_UP": "履约记录显示包裹已领取。",
    "DELIVERY_FAILED": "本次未妥投，待实际返站交接。",
    "STATION_RETURN_RECEIVED": "网点已实际收回包裹。",
    "RETURNED": "包裹已交给退回渠道。",
    "REROUTE_REQUEST": "已登记改上门诉求。",
}
DELIVERY_KINDS = {
    "DELIVERED_TO_RECIPIENT": "当面交接",
    "HOME": "当面交接",
    "DELIVERED_HOME": "当面交接",
    "LOCKER": "投柜",
    "DELIVERED_LOCKER": "投柜",
    "SHOP": "交给代收点",
    "DELIVERED": "实际交接",
    "STATION_PICKED_UP": "驿站领取",
}


def obj(value: object) -> dict:
    return value if isinstance(value, dict) else {}


def lookup(options: dict[str, str], key: object) -> str | None:
    return options.get(key) if isinstance(key, str) else None


def instant(value: object) -> datetime | None:
    if not isinstance(value, str) or len(value) > 40 or "T" not in value:
        return None
    try:
        stamp = datetime.fromisoformat(value)
        return stamp.astimezone(BEIJING) if stamp.tzinfo else None
    except (ValueError, OverflowError):
        return None


def format_time(stamp: datetime) -> str:
    return stamp.strftime("%Y-%m-%d %H:%M")


def dated_event(event: object, now: datetime) -> tuple[datetime, str] | None:
    event = obj(event)
    stamp = instant(event.get("occurredAt"))
    label = lookup(STAGES, event.get("eventType"))
    return (stamp, label) if stamp and stamp <= now and label else None


def reported_delivery_dispute(question: str) -> bool:
    return bool(REPORTED_DELIVERY.search(question) and NOT_IN_HAND.search(question))


def actual_delivery_sentence(data: dict, now: datetime) -> str | None:
    delivery = obj(data.get("actualDelivery"))
    delivered_at = instant(delivery.get("deliveredAt"))
    actual = lookup(DELIVERY_KINDS, delivery.get("kind"))
    if delivery.get("kind") == "DELIVERED_TO_RECIPIENT":
        actual = lookup({"SELF": "本人签收", "FAMILY": "家人代收", "GUARD": "门卫或物业代收"},
                        delivery.get("signType")) or actual
    if actual and delivered_at and delivered_at <= now:
        return f"实际交接时间为北京时间 {format_time(delivered_at)}，交接方式为{actual}。"
    return None


def read_facts(tool: Tool, data: dict, now: datetime, question: str = "") -> tuple[list[str], bool]:
    """Project only typed timestamps and known domain values into approved answer sentences."""
    actual_sentence = actual_delivery_sentence(data, now) if tool in {"facts", "eta"} else None
    if tool == "eta":
        if actual_sentence:
            return [actual_sentence], True
        eta = obj(data.get("eta")) if "eta" in data else data
        start = instant(eta.get("etaFrom"))
        end = instant(eta.get("etaUntil"))
        if (eta.get("availabilityStatus") == "AVAILABLE" and start and end and start <= end
                and end > now):
            return [f"预计送达时段为北京时间 {format_time(start)} 至 {format_time(end)}。"], True
        return ["当前暂无有效预计送达时段。"], False

    if tool == "timeline":
        events = data.get("timeline", data.get("events"))
        dated = [value for event in events if (value := dated_event(event, now))] if isinstance(events, list) else []
        if dated:
            stamp, label = max(dated, key=lambda entry: entry[0])
            return [f"最近一条可说明的交接记录（北京时间 {format_time(stamp)}）显示：{label}"], True
        return [], False

    stage = data.get("pickupStatus") or data.get("status") or data.get("stage")
    status = lookup(STAGES, stage)
    sentences = [status] if status else []
    usable = bool(status)
    reported_dispute = reported_delivery_dispute(question)
    if tool == "facts" and (ACTUAL.search(question) or reported_dispute
                            or (actual_sentence and NOT_IN_HAND.search(question))):
        if actual_sentence:
            sentences = [actual_sentence]
            usable = True
        else:
            no_actual = "当前没有可核实的实际交接时间和方式。"
            sentences.append(no_actual if reported_dispute else no_actual + "请通过页面联系入口核实。")
    if tool == "facts" and HOLDER.search(question):
        holder = lookup(HOLDERS, data.get("holderKind"))
        if holder:
            sentences.append(f"当前保管方是{holder}。")
            usable = True
        handover = dated_event(data.get("latestHandover"), now)
        if handover:
            stamp, label = handover
            sentences.append(f"最近交接（北京时间 {format_time(stamp)}）：{label}")
            usable = True
        if not holder:
            sentences.append("当前暂无可核实的保管方，请在页面联系网点核实。")
    if tool == "facts" and FAILURE.search(question):
        reason = lookup(FAILURE_REASONS, data.get("failureReason"))
        sentences.append(f"履约记录显示{reason}。" if reason else "当前尚无可核实的未妥投原因。")
        usable = usable or reason is not None
    exceptions: set[str] = set()
    exception_value = data.get("openExceptionType")
    if isinstance(exception_value, str):
        exceptions.add(exception_value)
    for item in data.get("openExceptions") if isinstance(data.get("openExceptions"), list) else []:
        if isinstance(item, str):
            exceptions.add(item)
    if data.get("rerouteRequested") is True:
        exceptions.add("REROUTE_REQUEST")
    if "REROUTE_REQUEST" in exceptions:
        sentences.append("网点正在跟进改上门诉求，保留原自取约定和当前保管安排。")
        usable = True
    if "DAMAGED" in exceptions or data.get("damageResolution") == "APPROVED_CONTINUE":
        sentences.append("履约记录注明外包装破损，请通过页面联系网点核实。")
        usable = True
        if data.get("damageResolution") == "APPROVED_CONTINUE":
            sentences.append("已有同意继续履约记录，请按约定当面验视。")
    return sentences, usable

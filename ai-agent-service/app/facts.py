from datetime import datetime, timedelta, timezone

from app.schemas import Tool


BEIJING = timezone(timedelta(hours=8))
STAGES = {
    "IN_STATION": "包裹在网点。",
    "INBOUND_RECEIVED": "网点已入站。",
    "COURIER_PICKED_UP": "配送员已领件。",
    "COURIER_LOAD_RETURNED": "配送员已回库。",
    "IN_TRANSFER": "包裹正在转运。",
    "AT_PICKUP_STATION": "驿站已接收包裹，请在页面确认是否备好。",
    "PENDING_STATION_RETURN": "本次未妥投，待实际返站交接。",
    "STATION_RETURNED": "网点已实际收回包裹。",
    "RETURNED_UPSTREAM": "包裹已交给退回渠道。",
    "DELIVERED_TO_RECIPIENT": "履约记录显示包裹已送达。",
    "INBOUND": "包裹已入库。",
    "AT_STATION": "包裹在网点。",
    "OUT_FOR_DELIVERY": "包裹正在派送。",
    "DELIVERED": "履约记录显示包裹已送达。",
    "STATION_ARRIVED": "驿站已接收包裹，备好后请按页面通知取件。",
    "STATION_PICKUP_READY": "驿站已备好待取，请按页面指引核对取件信息。",
    "STATION_PICKED_UP": "履约记录显示包裹已领取。",
    "DELIVERY_FAILED": "本次未妥投，待实际返站交接。",
    "STATION_RETURN_RECEIVED": "网点已实际收回包裹。",
    "RETURNED": "包裹已交给退回渠道。",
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


def read_facts(tool: Tool, data: dict, now: datetime) -> tuple[list[str], bool]:
    """Project only typed timestamps and known domain values into approved answer sentences."""
    delivery = obj(data.get("actualDelivery"))
    delivered_at = instant(delivery.get("deliveredAt"))
    actual = lookup(DELIVERY_KINDS, delivery.get("kind"))

    if actual and delivered_at and delivered_at <= now:
        return [f"实际交接时间为北京时间 {format_time(delivered_at)}，交接方式为{actual}。"], True
    if tool == "eta":
        eta = obj(data.get("eta")) if "eta" in data else data
        start = instant(eta.get("etaFrom"))
        end = instant(eta.get("etaUntil"))
        if (eta.get("availabilityStatus") == "AVAILABLE" and start and end and start <= end
                and end > now):
            return [f"预计送达时段为北京时间 {format_time(start)} 至 {format_time(end)}。"], True
        return ["当前暂无有效预计送达时段。"], False

    if tool == "timeline":
        events = data.get("timeline", data.get("events"))
        dated = []
        for event in events if isinstance(events, list) else []:
            if isinstance(event, dict):
                stamp = instant(event.get("occurredAt"))
                label = lookup(STAGES, event.get("eventType"))
                if stamp and stamp <= now and label:
                    dated.append((stamp, label))
        if dated:
            stamp, label = max(dated, key=lambda entry: entry[0])
            return [f"最近一条可说明的交接记录（北京时间 {format_time(stamp)}）显示：{label}"], True
        return [], False

    stage = data.get("pickupStatus") or data.get("status") or data.get("stage")
    status = lookup(STAGES, stage)
    sentences = [status] if status else []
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
    if "DAMAGED" in exceptions or data.get("damageResolution") == "APPROVED_CONTINUE":
        sentences.append("履约记录注明外包装破损，请通过页面联系网点核实。")
        if data.get("damageResolution") == "APPROVED_CONTINUE":
            sentences.append("已有同意继续履约记录，请按约定当面验视。")
    return sentences, bool(sentences)

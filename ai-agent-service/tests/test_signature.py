from datetime import datetime, timezone

from app.facts import actual_delivery_sentence


def test_signature_is_projected_only_for_home_delivery():
    now = datetime(2026, 12, 2, tzinfo=timezone.utc)
    delivery = {"kind": "DELIVERED_TO_RECIPIENT", "deliveredAt": "2026-12-01T11:00:00+08:00"}
    for sign, label in (("SELF", "本人签收"), ("FAMILY", "家人代收"), ("GUARD", "门卫或物业代收")):
        delivery["signType"] = sign
        assert label in actual_delivery_sentence({"actualDelivery": delivery}, now)
    delivery["signType"] = "untrusted"
    assert "untrusted" not in actual_delivery_sentence({"actualDelivery": delivery}, now)
    delivery.update(kind="STATION_PICKED_UP", signType="SELF")
    assert "本人签收" not in (actual_delivery_sentence({"actualDelivery": delivery}, now) or "")

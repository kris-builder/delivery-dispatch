package org.example.delivery.messaging;

import org.example.delivery.time.BeijingTime;
import org.example.delivery.settlement.SettlementLedgerService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class FulfillmentEventConsumer {
    private final JdbcClient jdbc;
    private final SettlementLedgerService ledger;

    FulfillmentEventConsumer(JdbcClient jdbc, SettlementLedgerService ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    void accrue(OutboxMessage message) {
        if ("PARCEL_DELIVERED".equals(message.type()) && "fulfillment-events".equals(message.topic())) {
            ledger.accrueDeliveredParcel(message.networkId(), message.parcelId(), message.waybillNo());
        }
    }

    void consume(OutboxMessage message, ParcelSnapshot parcel) {
        String stage = switch (message.type()) {
            case "PARCEL_INBOUND_RECEIVED" -> "IN_STATION";
            case "PARCEL_PICKED_UP" -> "OUT_FOR_DELIVERY";
            case "PARCEL_DELIVERED" -> "DELIVERED";
            case "PARCEL_DELIVERY_FAILED" -> "PENDING_STATION_RETURN";
            case "PARCEL_RETURNED_TO_STATION" -> "STATION_RETURNED";
            default -> throw new IllegalArgumentException("Unknown fulfillment event");
        };
        if (stage.equals(parcel.stage())) {
            notify(message, "MOCK_SMS", maskedPhone(parcel.phone()), switch (message.type()) {
                case "PARCEL_INBOUND_RECEIVED" -> "包裹已到站。";
                case "PARCEL_PICKED_UP" -> "包裹正在派送。";
                case "PARCEL_DELIVERED" -> "包裹已签收。";
                case "PARCEL_DELIVERY_FAILED" -> "本次派送未成功。";
                default -> "包裹已返站。";
            });
        }
    }

    void notify(OutboxMessage message, String channel, String target, String content) {
        jdbc.sql("""
                INSERT INTO notify_record (network_id, parcel_id, waybill_no, channel, template_code,
                    recipient_target, content, source_event_key, created_at)
                VALUES (:network, :parcel, :waybill, :channel, :type, :target, :content, :key, :now)
                ON DUPLICATE KEY UPDATE id = id
                """).param("network", message.networkId()).param("parcel", message.parcelId())
                .param("waybill", message.waybillNo()).param("channel", channel).param("type", message.type())
                .param("target", target).param("content", content).param("key", message.key())
                .param("now", BeijingTime.now()).update();
    }

    private static String maskedPhone(String phone) {
        if (phone == null || !phone.matches("(?:\\+86)?[0-9]{11}")) {
            return "****";
        }
        String number = phone.substring(phone.length() - 11);
        return number.substring(0, 3) + "****" + number.substring(7);
    }

    record ParcelSnapshot(String stage, String phone) {}
}

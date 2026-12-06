package org.example.delivery.messaging;

import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

@Component
class RetentionAlertConsumer {
    static final String UNASSIGNED = "RETENTION_6H_UNASSIGNED";
    static final String UNDELIVERED = "RETENTION_24H_UNDELIVERED";

    private final JdbcClient jdbc;
    private final FulfillmentEventConsumer notifications;

    RetentionAlertConsumer(JdbcClient jdbc, FulfillmentEventConsumer notifications) {
        this.jdbc = jdbc;
        this.notifications = notifications;
    }

    // The caller holds the parcel lock across the eligibility check and projection.
    void consume(OutboxMessage message, String stage) {
        String kind = switch (message.type()) {
            case "RETENTION_CHECK_6H" -> "IN_STATION".equals(stage) ? UNASSIGNED : null;
            case "RETENTION_CHECK_24H" ->
                    "OUT_FOR_DELIVERY".equals(stage) || "PENDING_STATION_RETURN".equals(stage) ? UNDELIVERED : null;
            default -> throw new IllegalArgumentException("Unknown retention check");
        };
        if (kind == null || superseded(message) || jdbc.sql("""
                SELECT 1 FROM parcel_exception WHERE parcel_id = :parcel AND network_id = :network
                  AND kind = :kind AND status = 'OPEN' LIMIT 1
                """).param("parcel", message.parcelId()).param("network", message.networkId())
                .param("kind", kind).query(Integer.class).optional().isPresent()) {
            return;
        }

        var now = BeijingTime.now();
        var inserted = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO parcel_exception (network_id, parcel_id, kind, discovered_phase, discovered_unit_id,
                    handling_unit_id, status, discovered_at)
                VALUES (:network, :parcel, :kind, 'DELAY_ALERT', :network, :network, 'OPEN', :now)
                """).param("network", message.networkId()).param("parcel", message.parcelId())
                .param("kind", kind).param("now", now).update(inserted, "id");
        String content = UNASSIGNED.equals(kind) ? "包裹到站已满 6 小时，仍在站内。" : "包裹领件已满 24 小时，仍未签收。";
        jdbc.sql("""
                INSERT INTO exception_action (exception_id, action_type, acted_at, reason, details)
                VALUES (:id, 'RETENTION_ALERT', :now, :reason, :details)
                """).param("id", inserted.getKey().longValue()).param("now", now)
                .param("reason", content).param("details", message.payload()).update();
        notifications.notify(message, "MOCK_PUSH", Long.toString(message.networkId()), content);
    }

    private boolean superseded(OutboxMessage message) {
        // A new receipt or pickup starts a new clock even if the parcel is back in the same stage.
        return jdbc.sql("""
                SELECT 1 FROM outbox_event WHERE network_id = :network AND parcel_id = :parcel
                  AND waybill_no = :waybill AND event_type = :type AND id > :id LIMIT 1
                """).param("network", message.networkId()).param("parcel", message.parcelId())
                .param("waybill", message.waybillNo()).param("type", message.type()).param("id", message.id())
                .query(Integer.class).optional().isPresent();
    }
}

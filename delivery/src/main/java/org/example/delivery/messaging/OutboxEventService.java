package org.example.delivery.messaging;

import org.example.delivery.governance.TraceContext;
import org.example.delivery.time.BeijingTime;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class OutboxEventService {
    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    OutboxEventService(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    public void append(long network, long parcel, String waybill, long sourceEvent, String type, int delay) {
        var now = BeijingTime.now();
        jdbc.sql("""
                INSERT INTO outbox_event (network_id, parcel_id, waybill_no, event_type, topic, sharding_key,
                    delay_seconds, deliver_after, payload_json, created_at, trace_id)
                VALUES (:network, :parcel, :waybill, :type, :topic, :waybill, :delay, :due,
                    JSON_OBJECT('sourceEventId', CAST(:event AS CHAR)), :now, :traceId)
                """).param("network", network).param("parcel", parcel).param("waybill", waybill)
                .param("type", type).param("topic", delay == 0 ? "fulfillment-events" : "retention-checks")
                .param("event", sourceEvent).param("delay", delay).param("now", now)
                .param("traceId", TraceContext.current()).param("due", now.plusSeconds(delay)).update();
        if (delay == 0) {
            events.publishEvent(new OutboxReady());
        }
    }

    record OutboxReady() {}
}

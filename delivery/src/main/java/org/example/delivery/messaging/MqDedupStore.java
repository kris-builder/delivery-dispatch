package org.example.delivery.messaging;

import static org.example.delivery.messaging.RocketMqTransport.Result.*;

import org.example.delivery.governance.TraceContext;
import org.example.delivery.messaging.FulfillmentEventConsumer.ParcelSnapshot;
import org.example.delivery.messaging.RocketMqTransport.Result;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MqDedupStore {
    private final JdbcClient jdbc;
    private final FulfillmentEventConsumer fulfillment;
    private final RetentionAlertConsumer retention;
    private final TransactionTemplate projection;
    private final TransactionTemplate processing;

    MqDedupStore(JdbcClient jdbc, FulfillmentEventConsumer fulfillment, RetentionAlertConsumer retention,
                 PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.fulfillment = fulfillment;
        this.retention = retention;
        projection = new TransactionTemplate(transactions);
        projection.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        processing = new TransactionTemplate(transactions);
        processing.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        processing.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result consume(OutboxMessage message) {
        var prior = jdbc.sql("SELECT consume_status FROM mq_consume_dedup WHERE biz_key=:key")
                .param("key", message.key()).query(String.class).optional();
        if (prior.filter("DONE"::equals).isPresent()) return DONE;
        if (prior.filter("DLQ"::equals).isPresent()) return DLQ;
        RuntimeException accrualFailure = null;
        try {
            fulfillment.accrue(message);
        } catch (RuntimeException failure) {
            accrualFailure = failure;
        }
        RuntimeException failure = accrualFailure;
        return processing.execute(status -> consumeInTransaction(message, failure));
    }

    private Result consumeInTransaction(OutboxMessage message, RuntimeException accrualFailure) {
        try (var trace = TraceContext.bind(message.traceId())) {
            var now = BeijingTime.now();
            // A duplicate takes an exclusive lock up front, avoiding shared-to-exclusive lock upgrades.
            jdbc.sql("""
                    INSERT INTO mq_consume_dedup (biz_key, consumer_group, topic, waybill_no,
                        consume_status, attempt_count, payload_json, created_at, updated_at)
                    VALUES (:key, 'delivery-projections', :topic, :waybill, 'PROCESSING', 0, :payload, :now, :now)
                    ON DUPLICATE KEY UPDATE id = id
                    """).param("key", message.key()).param("topic", message.topic()).param("waybill", message.waybillNo())
                    .param("payload", message.payload()).param("now", now).update();
            var state = lock(message.key());
            if ("DONE".equals(state.status())) {
                return DONE;
            }
            if ("DLQ".equals(state.status())) {
                return DLQ;
            }
            // The row lock guards in-flight work. Only committed failures leave PROCESSING rows.
            int attempt = state.attempts() + 1;
            try {
                projection.executeWithoutResult(ignored -> {
                    if (accrualFailure != null) throw accrualFailure;
                    project(message);
                });
            } catch (RuntimeException failure) {
                record(message.key(), attempt >= 3 ? "DLQ" : "PROCESSING", attempt, failure.getClass().getSimpleName());
                return attempt >= 3 ? DLQ : RETRY;
            }
            record(message.key(), "DONE", attempt, null);
            return DONE;
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void replay(long network, long id) {
        var message = jdbc.sql("""
                SELECT o.* FROM mq_consume_dedup d JOIN outbox_event o ON d.biz_key = CONCAT('outbox:', o.id)
                WHERE d.id = :id AND o.network_id = :network
                """).param("id", id).param("network", network).query(OutboxMessage::read).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND,
                        "RESOURCE_NOT_FOUND", "未查到该消息。"));
        String current = jdbc.sql("SELECT consume_status FROM mq_consume_dedup WHERE id=:id")
                .param("id", id).query(String.class).single();
        if (!"DLQ".equals(current)) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "MESSAGE_NOT_IN_DLQ", "仅可重放死信消息。");
        }
        fulfillment.accrue(message);
        processing.executeWithoutResult(ignored -> replayInTransaction(message));
    }

    private void replayInTransaction(OutboxMessage message) {
        try (var trace = TraceContext.bind(message.traceId())) {
            // Match OutboxRelay lock order: outbox_event -> mq_consume_dedup -> parcel.
            jdbc.sql("SELECT id FROM outbox_event WHERE id = :id FOR UPDATE")
                    .param("id", message.id()).query(Long.class).optional();
            var state = lock(message.key());
            if (!"DLQ".equals(state.status())) {
                throw new ApiProblems.Failure(HttpStatus.CONFLICT, "MESSAGE_NOT_IN_DLQ", "仅可重放死信消息。");
            }
            project(message);
            var now = BeijingTime.now();
            record(message.key(), "DONE", state.attempts() + 1, null);
            jdbc.sql("""
                    UPDATE outbox_event SET status = 'SENT', sent_at = :now, last_error = NULL
                    WHERE id = :id AND status = 'FAILED'
                    """).param("id", message.id()).param("now", now).update();
        }
    }

    private void project(OutboxMessage message) {
        var parcel = jdbc.sql("""
                SELECT stage, recipient_phone FROM parcel
                WHERE id = :parcel AND network_id = :network AND waybill_no = :waybill FOR UPDATE
                """).param("parcel", message.parcelId()).param("network", message.networkId())
                .param("waybill", message.waybillNo())
                .query((row, index) -> new ParcelSnapshot(row.getString("stage"), row.getString("recipient_phone")))
                .optional();
        parcel.ifPresent(snapshot -> {
            if ("retention-checks".equals(message.topic())) {
                retention.consume(message, snapshot.stage());
            } else {
                fulfillment.consume(message, snapshot);
            }
        });
    }

    private State lock(String key) {
        return jdbc.sql("""
                SELECT consume_status, attempt_count FROM mq_consume_dedup WHERE biz_key = :key FOR UPDATE
                """).param("key", key).query((row, index) -> new State(row.getString(1), row.getInt(2))).single();
    }

    private void record(String key, String status, int attempt, String error) {
        var now = BeijingTime.now();
        jdbc.sql("""
                UPDATE mq_consume_dedup SET consume_status = :status, attempt_count = :attempt,
                    last_error = :error, updated_at = :now, completed_at = :completed WHERE biz_key = :key
                """).param("key", key).param("status", status).param("attempt", attempt).param("error", error)
                .param("now", now).param("completed", "DONE".equals(status) ? now : null).update();
    }

    private record State(String status, int attempts) {}
}

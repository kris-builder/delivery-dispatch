package org.example.delivery.messaging;

import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.time.BeijingTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class OutboxRelay {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    private final JdbcClient jdbc;
    private final RocketMqTransport transport;
    private final RocketMqProperties properties;
    private final TransactionTemplate transaction;
    private final AtomicBoolean wakeQueued = new AtomicBoolean();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("outbox-relay").factory());

    OutboxRelay(JdbcClient jdbc, RocketMqTransport transport, RocketMqProperties properties,
                PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transport = transport;
        this.properties = properties;
        transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @PostConstruct
    void schedule() {
        if (properties.enabled()) {
            executor.scheduleWithFixedDelay(this::poll, properties.pollMillis(), properties.pollMillis(),
                    TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    @TransactionalEventListener
    void afterCommit(OutboxEventService.OutboxReady event) {
        if (properties.enabled() && !executor.isShutdown() && wakeQueued.compareAndSet(false, true)) {
            try {
                executor.execute(() -> {
                    wakeQueued.set(false);
                    poll();
                });
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                wakeQueued.set(false);
            }
        }
    }

    private void poll() {
        try {
            relayPending(BeijingTime.now());
        } catch (RuntimeException failure) {
            LOG.warn("Outbox poll failed ({})", failure.getClass().getSimpleName());
        }
    }

    public int relayPending(LocalDateTime now) {
        var ids = jdbc.sql("""
                SELECT o.id FROM outbox_event o
                WHERE o.status = 'PENDING' AND o.deliver_after <= :now
                  AND NOT EXISTS (
                    SELECT 1 FROM outbox_event earlier
                    WHERE earlier.waybill_no = o.waybill_no AND earlier.network_id = o.network_id
                      AND earlier.id < o.id AND earlier.status = 'PENDING'
                      AND earlier.delay_seconds = 0 AND o.delay_seconds = 0
                  )
                ORDER BY o.deliver_after, o.id LIMIT 100
                """).param("now", now).query(Long.class).list();
        int processed = 0;
        for (long id : ids) {
            if (Boolean.TRUE.equals(transaction.execute(status -> relay(id, now)))) {
                processed++;
            }
        }
        return processed;
    }

    private boolean relay(long id, LocalDateTime due) {
        var row = jdbc.sql("""
                SELECT * FROM outbox_event
                WHERE id = :id AND status = 'PENDING' AND deliver_after <= :due FOR UPDATE
                """).param("id", id).param("due", due).query(OutboxMessage::read).optional();
        if (row.isEmpty()) {
            return false;
        }
        try (var trace = TraceContext.bind(row.get().traceId())) {
            var result = transport.send(row.get());
            var now = BeijingTime.now();
            jdbc.sql("""
                    UPDATE outbox_event SET status = :status, sent_at = :sent,
                        retry_count = retry_count + :failed, last_error = :error,
                        deliver_after = CASE WHEN :retry THEN :next ELSE deliver_after END
                    WHERE id = :id
                    """).param("id", id).param("status", switch (result) {
                        case DONE -> "SENT";
                        case RETRY -> "PENDING";
                        case DLQ -> "FAILED";
                    }).param("sent", result == RocketMqTransport.Result.RETRY ? null : now)
                    .param("failed", result == RocketMqTransport.Result.DONE ? 0 : 1)
                    .param("error", result == RocketMqTransport.Result.DONE ? null : result.name())
                    .param("retry", result == RocketMqTransport.Result.RETRY)
                    .param("next", (due.isAfter(now) ? due : now).plusSeconds(1)).update();
            return true;
        }
    }
}

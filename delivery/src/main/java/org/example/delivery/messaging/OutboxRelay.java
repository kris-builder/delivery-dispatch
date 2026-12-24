package org.example.delivery.messaging;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.example.delivery.governance.BusinessMetrics;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class OutboxRelay {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    private static final long MAX_BACKOFF_SECONDS = 60L;

    private final JdbcClient jdbc;
    private final RocketMqTransport transport;
    private final RocketMqProperties properties;
    private final BusinessMetrics metrics;
    private final TransactionTemplate transaction;
    private final boolean faultDemoAllowed;
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean wakeQueued = new AtomicBoolean();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("outbox-relay").factory());

    OutboxRelay(JdbcClient jdbc, RocketMqTransport transport, RocketMqProperties properties,
                PlatformTransactionManager transactions, Environment environment, BusinessMetrics metrics,
                @Value("${delivery.ops.fault-demo-enabled:false}") boolean faultDemoEnabled) {
        this.jdbc = jdbc;
        this.transport = transport;
        this.properties = properties;
        this.metrics = metrics;
        this.faultDemoAllowed = faultDemoEnabled && !environment.acceptsProfiles(Profiles.of("prod"));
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
        if (properties.enabled() && !paused.get() && !executor.isShutdown() && wakeQueued.compareAndSet(false, true)) {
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
        if (paused.get()) {
            return;
        }
        try {
            relayPending(null, BeijingTime.now(), true);
        } catch (RuntimeException failure) {
            LOG.warn("Outbox poll failed ({})", failure.getClass().getSimpleName());
        }
    }

    public boolean isPaused() {
        return paused.get();
    }

    public boolean isFaultDemoAllowed() {
        return faultDemoAllowed;
    }

    public void pause() {
        requireFaultDemoAllowed();
        paused.set(true);
        LOG.warn("Outbox relay paused by fault-recovery demo control");
    }

    public int resumeAndRelay() {
        requireFaultDemoAllowed();
        // Drain before clearing paused so background poll() cannot race and steal the count.
        int relayed = relayPending(null, BeijingTime.now(), false);
        paused.set(false);
        LOG.info("Outbox relay resumed by fault-recovery demo control (relayed={})", relayed);
        return relayed;
    }

    public int resumeAndRelay(long networkId) {
        requireFaultDemoAllowed();
        int relayed = relayPending(networkId, BeijingTime.now(), false);
        paused.set(false);
        LOG.info("Outbox relay resumed for network {} by fault-recovery demo control (relayed={})", networkId, relayed);
        return relayed;
    }

    public RedeliverOutcome redeliver(long networkId, long outboxId) {
        requireFaultDemoAllowed();
        var message = jdbc.sql("""
                SELECT * FROM outbox_event WHERE id = :id AND network_id = :network
                """).param("id", outboxId).param("network", networkId)
                .query(OutboxMessage::read).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到该发件箱消息。"));
        try (var trace = TraceContext.bind(message.traceId())) {
            var result = transport.send(message);
            return new RedeliverOutcome(message.id(), message.waybillNo(), message.type(), result.name());
        }
    }

    public int relayPending(LocalDateTime now) {
        return relayPending(null, now, false);
    }

    public int relayPending(long networkId, LocalDateTime now) {
        return relayPending(networkId, now, false);
    }

    private int relayPending(Long networkId, LocalDateTime now, boolean stopWhenPaused) {
        List<Long> ids = jdbc.sql("""
                SELECT o.id FROM outbox_event o
                WHERE o.status = 'PENDING' AND o.deliver_after <= :now
                  AND (:network IS NULL OR o.network_id = :network)
                  AND NOT EXISTS (
                    SELECT 1 FROM outbox_event earlier
                    WHERE earlier.waybill_no = o.waybill_no AND earlier.network_id = o.network_id
                      AND earlier.id < o.id AND earlier.status = 'PENDING'
                      AND earlier.delay_seconds = 0 AND o.delay_seconds = 0
                  )
                ORDER BY o.deliver_after, o.id LIMIT 100
                """).param("now", now).param("network", networkId).query(Long.class).list();
        int processed = 0;
        for (long id : ids) {
            if (stopWhenPaused && paused.get()) {
                break;
            }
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
                """).param("id", id).param("due", due)
                .query((rs, index) -> new PendingRow(OutboxMessage.read(rs, index), rs.getInt("retry_count"),
                        rs.getObject("deliver_after", LocalDateTime.class)))
                .optional();
        if (row.isEmpty()) {
            return false;
        }
        var pending = row.get();
        try (var trace = TraceContext.bind(pending.message().traceId())) {
            var result = transport.send(pending.message());
            var now = BeijingTime.now();
            long backoffSeconds = Math.min(MAX_BACKOFF_SECONDS, 1L << Math.min(Math.max(pending.retryCount(), 0), 6));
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
                    .param("next", (due.isAfter(now) ? due : now).plusSeconds(backoffSeconds)).update();
            if (result == RocketMqTransport.Result.DONE && pending.deliverAfter() != null) {
                metrics.recordOutboxConsumeLag(pending.message().networkId(), Duration.between(pending.deliverAfter(), now));
            }
            return true;
        }
    }

    private void requireFaultDemoAllowed() {
        if (!faultDemoAllowed) {
            throw new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FAULT_DEMO_DISABLED",
                    "当前环境未开启故障演练控制开关。");
        }
    }

    private record PendingRow(OutboxMessage message, int retryCount, LocalDateTime deliverAfter) {}
    public record RedeliverOutcome(long outboxId, String waybillNo, String eventType, String result) {}
}

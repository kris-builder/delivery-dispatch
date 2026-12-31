package org.example.delivery.governance;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import org.example.delivery.fulfillment.PickupCodeAttempts;
import org.example.delivery.time.BeijingTime;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Registers real Prometheus/Micrometer business metrics and serves per-network live observability snapshots.
 */
@Component
public class BusinessMetrics {
    private static final long GLOBAL_GAUGE_CACHE_NANOS = Duration.ofSeconds(5).toNanos();

    private final MeterRegistry registry;
    private final JdbcClient jdbc;
    private final ObjectProvider<PickupCodeAttempts> pickupAttempts;

    private final Counter inboundSuccess;
    private final Counter inboundDuplicate;
    private final Counter inboundError;
    private final Counter courierDelivered;
    private final Counter courierFailed;
    private final Timer outboxConsumeLag;

    private final ConcurrentHashMap<Long, NetworkCounters> perNetwork = new ConcurrentHashMap<>();
    private final Object gaugeLock = new Object();
    private volatile CachedGauges cachedGauges = CachedGauges.EMPTY;

    public BusinessMetrics(MeterRegistry registry, JdbcClient jdbc,
                           ObjectProvider<PickupCodeAttempts> pickupAttempts) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.pickupAttempts = pickupAttempts;

        this.inboundSuccess = Counter.builder("delivery_inbound_scans_total")
                .description("Inbound parcel scan outcomes")
                .tag("outcome", "success")
                .register(registry);
        this.inboundDuplicate = Counter.builder("delivery_inbound_scans_total")
                .description("Inbound parcel scan outcomes")
                .tag("outcome", "duplicate")
                .register(registry);
        this.inboundError = Counter.builder("delivery_inbound_scans_total")
                .description("Inbound parcel scan outcomes")
                .tag("outcome", "error")
                .register(registry);
        this.courierDelivered = Counter.builder("delivery_courier_outcomes_total")
                .description("Courier home delivery outcomes")
                .tag("outcome", "delivered")
                .register(registry);
        this.courierFailed = Counter.builder("delivery_courier_outcomes_total")
                .description("Courier home delivery outcomes")
                .tag("outcome", "failed")
                .register(registry);
        this.outboxConsumeLag = Timer.builder("delivery_outbox_consume_lag")
                .description("Latency from outbox due time to successful consumer completion")
                .publishPercentiles(0.5, 0.95)
                .register(registry);

        Gauge.builder("delivery_pending_area_parcels", this, m -> m.globalGauges().pendingArea())
                .description("In-station parcels awaiting area assignment")
                .register(registry);
        Gauge.builder("delivery_pending_return_parcels", this, m -> m.globalGauges().pendingReturn())
                .description("Open delivery problems awaiting network handling")
                .register(registry);
        Gauge.builder("delivery_outbox_pending_messages", this, m -> m.globalGauges().outboxPending())
                .description("Pending outbox messages awaiting relay")
                .register(registry);
        Gauge.builder("delivery_outbox_dlq_messages", this, m -> m.globalGauges().dlqCount())
                .description("Dead-letter messages awaiting operator replay")
                .register(registry);
        Gauge.builder("delivery_settlement_open_diffs", this, m -> m.globalGauges().openSettlementDiffs())
                .description("Unresolved settlement reconciliation differences")
                .register(registry);
        Gauge.builder("delivery_pickup_guard_fallbacks", this, BusinessMetrics::pickupFallbackCount)
                .description("Pickup-code guard fallbacks from Redis to local memory")
                .register(registry);
    }

    public void recordInboundSuccess(long networkId) {
        runAfterCommit(() -> {
            inboundSuccess.increment();
            networkCounters(networkId).inboundSuccess.increment();
        });
    }

    public void recordInboundDuplicate(long networkId) {
        runAfterCommit(() -> {
            inboundDuplicate.increment();
            networkCounters(networkId).inboundDuplicate.increment();
        });
    }

    public void recordInboundError(long networkId) {
        inboundError.increment();
        networkCounters(networkId).inboundError.increment();
    }

    public void recordCourierDelivered(long networkId) {
        runAfterCommit(() -> {
            courierDelivered.increment();
            networkCounters(networkId).courierDelivered.increment();
        });
    }

    public void recordCourierFailed(long networkId) {
        runAfterCommit(() -> {
            courierFailed.increment();
            networkCounters(networkId).courierFailed.increment();
        });
    }

    public void recordOutboxConsumeLag(long networkId, Duration lag) {
        Duration effective = (lag == null || lag.isNegative()) ? Duration.ZERO : lag;
        runAfterCommit(() -> {
            outboxConsumeLag.record(effective);
            NetworkCounters counters = networkCounters(networkId);
            counters.outboxLagCount.increment();
            counters.outboxLagNanos.add(effective.toNanos());
        });
    }

    public void invalidateGaugeCache() {
        cachedGauges = cachedGauges.expired();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public BusinessSnapshot snapshotForNetwork(long networkId, boolean relayPaused, boolean faultDemoEnabled) {
        LocalDateTime now = BeijingTime.now();
        LocalDateTime oneMinuteAgo = now.minusMinutes(1);
        LocalDateTime startOfToday = now.toLocalDate().atStartOfDay();

        long inboundLastMinute = jdbc.sql("""
                SELECT COUNT(*) FROM inbound_receipt r
                JOIN parcel p ON p.id = r.parcel_id
                WHERE p.network_id = :network AND r.voided_at IS NULL AND r.received_at >= :since
                """).param("network", networkId).param("since", oneMinuteAgo).query(Long.class).single();
        long inboundToday = jdbc.sql("""
                SELECT COUNT(*) FROM inbound_receipt r
                JOIN parcel p ON p.id = r.parcel_id
                WHERE p.network_id = :network AND r.voided_at IS NULL AND r.received_at >= :since
                """).param("network", networkId).param("since", startOfToday).query(Long.class).single();
        long pendingArea = jdbc.sql("""
                SELECT COUNT(*) FROM parcel
                WHERE network_id = :network AND stage = 'IN_STATION' AND address_area_id IS NULL
                """).param("network", networkId).query(Long.class).single();
        long pendingReturn = jdbc.sql("""
                SELECT COUNT(*) FROM issue_case
                WHERE network_id=:network AND category='DELIVERY' AND kind='DELIVERY_PROBLEM' AND status='OPEN'
                """).param("network", networkId).query(Long.class).single();
        long outboxPending = jdbc.sql("""
                SELECT COUNT(*) FROM outbox_event
                WHERE network_id = :network AND status = 'PENDING' AND deliver_after <= :now
                """).param("network", networkId).param("now", now).query(Long.class).single();
        long outboxFailed = jdbc.sql("""
                SELECT COUNT(*) FROM outbox_event
                WHERE network_id = :network AND status = 'FAILED'
                """).param("network", networkId).query(Long.class).single();
        long dlqCount = jdbc.sql("""
                SELECT COUNT(*) FROM mq_consume_dedup d
                JOIN outbox_event o ON d.biz_key = CONCAT('outbox:', o.id)
                WHERE o.network_id = :network AND d.consume_status = 'DLQ'
                """).param("network", networkId).query(Long.class).single();
        long maxPendingAgeSeconds = jdbc.sql("""
                SELECT COALESCE(MAX(GREATEST(0, TIMESTAMPDIFF(SECOND, deliver_after, :now))), 0)
                FROM outbox_event
                WHERE network_id = :network AND status = 'PENDING' AND deliver_after <= :now
                """).param("network", networkId).param("now", now).query(Long.class).single();
        long openSettlementDiffs = jdbc.sql("""
                SELECT COUNT(*) FROM settlement_reconcile_diff
                WHERE network_id = :network AND status = 'OPEN'
                """).param("network", networkId).query(Long.class).single();

        NetworkCounters scoped = perNetwork.get(networkId);
        long scanSuccess = scoped == null ? 0L : scoped.inboundSuccess.sum();
        long scanDup = scoped == null ? 0L : scoped.inboundDuplicate.sum();
        long scanErr = scoped == null ? 0L : scoped.inboundError.sum();
        long scanTotal = scanSuccess + scanDup + scanErr;
        double scanSuccessRate = scanTotal == 0 ? 1.0 : round4((double) (scanSuccess + scanDup) / scanTotal);

        long delSuccess = scoped == null ? 0L : scoped.courierDelivered.sum();
        long delFail = scoped == null ? 0L : scoped.courierFailed.sum();
        long delTotal = delSuccess + delFail;
        double deliveryFailureRate = delTotal == 0 ? 0.0 : round4((double) delFail / delTotal);

        long lagCount = scoped == null ? 0L : scoped.outboxLagCount.sum();
        double outboxAvgLagMs = lagCount == 0 ? 0.0
                : round2((double) scoped.outboxLagNanos.sum() / lagCount / 1_000_000.0);
        double apiP95Ms = round2(computeApiP95Ms());

        return new BusinessSnapshot(
                inboundLastMinute, inboundToday,
                scanSuccess, scanDup, scanErr, scanSuccessRate,
                pendingArea,
                delSuccess, delFail, deliveryFailureRate,
                pendingReturn,
                outboxPending, outboxFailed, dlqCount, relayPaused, faultDemoEnabled,
                outboxAvgLagMs, maxPendingAgeSeconds,
                openSettlementDiffs,
                apiP95Ms,
                pickupFallbackCount(),
                BeijingTime.fromDatabase(now));
    }

    private NetworkCounters networkCounters(long networkId) {
        return perNetwork.computeIfAbsent(networkId, ignored -> new NetworkCounters());
    }

    private double computeApiP95Ms() {
        List<HistogramSnapshot> snapshots = new ArrayList<>();
        TreeSet<Double> bucketBounds = new TreeSet<>();
        long totalCount = 0L;
        double maxFallbackMs = 0.0;

        for (Timer timer : registry.find("http.server.requests").timers()) {
            String uri = timer.getId().getTag("uri");
            if (isStreamingUri(uri)) {
                continue;
            }
            HistogramSnapshot snapshot = timer.takeSnapshot();
            if (snapshot.count() <= 0) {
                continue;
            }
            snapshots.add(snapshot);
            totalCount += snapshot.count();
            maxFallbackMs = Math.max(maxFallbackMs, snapshot.max(TimeUnit.MILLISECONDS));
            for (CountAtBucket cab : snapshot.histogramCounts()) {
                double boundMs = cab.bucket(TimeUnit.MILLISECONDS);
                if (Double.isFinite(boundMs)) {
                    bucketBounds.add(boundMs);
                }
            }
        }
        if (totalCount == 0L) {
            return 0.0;
        }
        if (bucketBounds.isEmpty()) {
            return maxFallbackMs;
        }

        double target = totalCount * 0.95;
        double prevBound = 0.0;
        double prevCumulative = 0.0;
        for (double bound : bucketBounds) {
            double cumulative = 0.0;
            for (HistogramSnapshot snapshot : snapshots) {
                cumulative += cumulativeAt(snapshot, bound);
            }
            if (cumulative >= target) {
                if (cumulative <= prevCumulative) {
                    return bound;
                }
                double fraction = (target - prevCumulative) / (cumulative - prevCumulative);
                return prevBound + fraction * (bound - prevBound);
            }
            prevBound = bound;
            prevCumulative = cumulative;
        }
        return maxFallbackMs;
    }

    private static double cumulativeAt(HistogramSnapshot snapshot, double boundMs) {
        CountAtBucket[] buckets = snapshot.histogramCounts();
        if (buckets.length == 0) {
            return snapshot.max(TimeUnit.MILLISECONDS) <= boundMs ? snapshot.count() : 0.0;
        }
        double matched = 0.0;
        for (CountAtBucket cab : buckets) {
            double upper = cab.bucket(TimeUnit.MILLISECONDS);
            if (upper <= boundMs) {
                matched = cab.count();
            } else {
                break;
            }
        }
        return matched;
    }

    private static boolean isStreamingUri(String uri) {
        return uri != null && (uri.contains("intercept-events") || uri.contains("/stream"));
    }

    private long pickupFallbackCount() {
        PickupCodeAttempts attempts = pickupAttempts.getIfAvailable();
        return attempts == null ? 0L : attempts.fallbackCount();
    }

    private CachedGauges globalGauges() {
        long nowNanos = System.nanoTime();
        CachedGauges current = cachedGauges;
        if (current.isFresh(nowNanos)) {
            return current;
        }
        synchronized (gaugeLock) {
            nowNanos = System.nanoTime();
            current = cachedGauges;
            if (current.isFresh(nowNanos)) {
                return current;
            }
            try {
                long pendingArea = jdbc.sql(
                        "SELECT COUNT(*) FROM parcel WHERE stage = 'IN_STATION' AND address_area_id IS NULL")
                        .query(Long.class).single();
                long pendingReturn = jdbc.sql(
                        "SELECT COUNT(*) FROM issue_case WHERE category='DELIVERY' AND kind='DELIVERY_PROBLEM' AND status='OPEN'")
                        .query(Long.class).single();
                long outboxPending = jdbc.sql(
                        "SELECT COUNT(*) FROM outbox_event WHERE status = 'PENDING' AND deliver_after <= :now")
                        .param("now", BeijingTime.now()).query(Long.class).single();
                long dlqCount = jdbc.sql(
                        "SELECT COUNT(*) FROM mq_consume_dedup WHERE consume_status = 'DLQ'")
                        .query(Long.class).single();
                long openDiffs = jdbc.sql(
                        "SELECT COUNT(*) FROM settlement_reconcile_diff WHERE status = 'OPEN'")
                        .query(Long.class).single();
                CachedGauges fresh = new CachedGauges(true, nowNanos,
                        pendingArea, pendingReturn, outboxPending, dlqCount, openDiffs);
                cachedGauges = fresh;
                return fresh;
            } catch (DataAccessException unavailable) {
                CachedGauges backedOff = current.backoffUntil(nowNanos);
                cachedGauges = backedOff;
                return backedOff;
            }
        }
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static final class NetworkCounters {
        final LongAdder inboundSuccess = new LongAdder();
        final LongAdder inboundDuplicate = new LongAdder();
        final LongAdder inboundError = new LongAdder();
        final LongAdder courierDelivered = new LongAdder();
        final LongAdder courierFailed = new LongAdder();
        final LongAdder outboxLagCount = new LongAdder();
        final LongAdder outboxLagNanos = new LongAdder();
    }

    private record CachedGauges(boolean initialized, long fetchedAtNanos, long pendingArea, long pendingReturn,
                                long outboxPending, long dlqCount, long openSettlementDiffs) {
        static final CachedGauges EMPTY = new CachedGauges(false, 0L, 0L, 0L, 0L, 0L, 0L);

        boolean isFresh(long nowNanos) {
            return initialized && (nowNanos - fetchedAtNanos) < GLOBAL_GAUGE_CACHE_NANOS;
        }

        CachedGauges expired() {
            return new CachedGauges(false, fetchedAtNanos, pendingArea, pendingReturn,
                    outboxPending, dlqCount, openSettlementDiffs);
        }

        CachedGauges backoffUntil(long nowNanos) {
            return new CachedGauges(true, nowNanos, pendingArea, pendingReturn,
                    outboxPending, dlqCount, openSettlementDiffs);
        }
    }

    public record BusinessSnapshot(
            long inboundLastMinute,
            long inboundToday,
            long inboundScanSuccessCount,
            long inboundDuplicateCount,
            long inboundErrorCount,
            double inboundScanSuccessRate,
            long pendingAreaCount,
            long deliverySuccessCount,
            long deliveryFailureCount,
            double deliveryFailureRate,
            long pendingReturnCount,
            long outboxPendingCount,
            long outboxFailedCount,
            long dlqCount,
            boolean relayPaused,
            boolean faultDemoEnabled,
            double outboxAvgLagMs,
            long outboxMaxPendingAgeSeconds,
            long openSettlementDiffCount,
            double apiP95Ms,
            long pickupGuardFallbackCount,
            OffsetDateTime checkedAt) {}
}

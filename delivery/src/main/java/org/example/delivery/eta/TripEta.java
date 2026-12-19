package org.example.delivery.eta;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.example.delivery.time.BeijingTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class TripEta {
    private static final String PENDING_PARCELS = """
            SELECT s.stop_no, s.area_id, s.multi_parcel, i.parcel_id, i.trip_id, i.route_version,
                   s.longitude, s.latitude, p.network_id
            FROM trip_stop s
            JOIN trip_stop_item i USING (trip_id, route_version, stop_no)
            JOIN trip_parcel tp ON tp.trip_id = i.trip_id AND tp.active_parcel_id = i.parcel_id
            JOIN delivery_trip t ON t.id = i.trip_id AND t.route_version = i.route_version
            JOIN parcel p ON p.id = i.parcel_id AND p.network_id = t.origin_unit_id
            WHERE t.status = 'OPEN' AND s.state = 'PENDING'
              AND p.stage = 'OUT_FOR_DELIVERY' AND p.holder_kind = 'WORKER' AND p.holder_worker_id = t.worker_id
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    TripEta(JdbcClient jdbc, ObjectMapper json, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    // The caller already holds the trip and affected trip-parcel locks and has written the fulfillment result.
    @Transactional(propagation = Propagation.MANDATORY)
    public void parcelChanged(long tripId, long parcelId, LocalDateTime now) {
        var stop = jdbc.sql("""
                SELECT s.route_version, s.stop_no, s.state
                FROM trip_stop s
                JOIN delivery_trip t ON t.id = s.trip_id AND t.route_version = s.route_version
                JOIN trip_stop_item i ON i.trip_id = s.trip_id
                    AND i.route_version = s.route_version AND i.stop_no = s.stop_no
                WHERE s.trip_id = :trip AND i.parcel_id = :parcel
                """)
                .param("trip", tripId).param("parcel", parcelId)
                .query((row, i) -> new Stop(row.getLong(1), row.getInt(2), row.getString(3))).optional();
        if (stop.isEmpty()) {
            return;
        }
        var affected = stop.orElseThrow();
        if ("PENDING".equals(affected.state()) && !hasPendingItems(tripId, affected.number())) {
            settleStop(tripId, affected);
        }
        invalidate(tripId, now);
        events.publishEvent(new RefreshRequested(tripId));
    }

    private boolean hasPendingItems(long tripId, int stopNo) {
        return jdbc.sql("SELECT EXISTS (" + PENDING_PARCELS + " AND s.trip_id = :trip AND s.stop_no = :stop)")
                .param("trip", tripId).param("stop", stopNo).query(Boolean.class).single();
    }

    private void settleStop(long tripId, Stop stop) {
        var lastDelivery = jdbc.sql("""
                SELECT MAX(r.completed_at)
                FROM trip_stop_item i
                JOIN trip_parcel tp ON tp.trip_id = i.trip_id AND tp.parcel_id = i.parcel_id
                JOIN delivery_result r ON r.event_id = tp.closed_event_id AND r.kind = 'DELIVERED_TO_RECIPIENT'
                WHERE i.trip_id = :trip AND i.route_version = :version AND i.stop_no = :stop
                """).param("trip", tripId).param("version", stop.version()).param("stop", stop.number())
                .query(LocalDateTime.class).optional();
        Integer seconds = null;
        if (lastDelivery.isPresent()) {
            var prior = jdbc.sql("SELECT MAX(completed_at) FROM trip_stop WHERE trip_id = :trip")
                    .param("trip", tripId).query(LocalDateTime.class).optional();
            if (prior.isPresent()) {
                long gap = Duration.between(prior.orElseThrow(), lastDelivery.orElseThrow()).toSeconds();
                // Ignore out-of-order observations and long gaps between delivery work.
                if (gap > 0 && gap <= 3600) {
                    seconds = (int) gap;
                }
            }
        }
        jdbc.sql("""
                UPDATE trip_stop SET state = :state, completed_at = :completed, segment_seconds = :seconds
                WHERE trip_id = :trip AND route_version = :version AND stop_no = :stop
                """).param("state", lastDelivery.isPresent() ? "COMPLETED" : "SKIPPED")
                .param("completed", lastDelivery.orElse(null)).param("seconds", seconds)
                .param("trip", tripId).param("version", stop.version()).param("stop", stop.number()).update();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void invalidate(long tripId, LocalDateTime now) {
        jdbc.sql("""
                UPDATE eta_estimate SET superseded_at = :now
                WHERE trip_id = :trip AND superseded_at IS NULL
                """).param("trip", tripId).param("now", now).update();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void pickupChanged(long tripId, LocalDateTime now) {
        invalidate(tripId, now);
        events.publishEvent(new RefreshRequested(tripId));
    }

    // Derive a default order within the authorized read snapshot. Manual routes remain authoritative.
    Map<Long, Estimate> defaultEstimates(List<Long> parcelIds) {
        if (parcelIds.isEmpty()) return Map.of();
        var targets = jdbc.sql("""
                SELECT ordered.parcel_id, ordered.trip_id, ordered.network_id, ordered.area_id, ordered.route_version,
                       ordered.stop_index
                FROM (
                    SELECT p.id AS parcel_id, t.id AS trip_id, p.network_id, p.address_area_id AS area_id, t.route_version,
                           ROW_NUMBER() OVER (PARTITION BY t.id
                               ORDER BY p.address_area_id IS NULL, p.address_area_id, p.waybill_no, p.id) - 1 AS stop_index
                    FROM delivery_trip t JOIN trip_parcel tp ON tp.trip_id=t.id AND tp.active_parcel_id IS NOT NULL
                    JOIN parcel p ON p.id=tp.parcel_id AND p.network_id=t.origin_unit_id
                    WHERE t.status IN ('OPEN', 'ROLLED_OVER') AND p.stage='OUT_FOR_DELIVERY' AND p.holder_kind='WORKER'
                      AND p.holder_worker_id=t.worker_id
                      AND t.id IN (SELECT tp2.trip_id FROM trip_parcel tp2 WHERE tp2.active_parcel_id IN (:parcels))
                      AND NOT EXISTS (SELECT 1 FROM trip_stop s WHERE s.trip_id=t.id AND s.route_version=t.route_version)
                ) ordered WHERE ordered.parcel_id IN (:parcels)
                """).param("parcels", parcelIds).query((row, index) -> new DefaultTarget(
                row.getLong("parcel_id"), row.getLong("trip_id"), row.getLong("network_id"),
                row.getObject("area_id", Long.class), row.getLong("route_version"), row.getInt("stop_index"))).list();
        var result = new HashMap<Long, Estimate>();
        var histories = new HashMap<Long, List<EtaDistribution.Sample>>();
        var now = BeijingTime.now();
        for (var target : targets) {
            var samples = histories.computeIfAbsent(target.tripId(),
                    id -> history(id, target.networkId(), now, false).stream().map(HistorySample::value).toList());
            var window = EtaDistribution.estimate(now, target.areaId(), false, target.index(), samples);
            int lower = window.lowerSeconds() == null ? 300 : window.lowerSeconds();
            int upper = window.upperSeconds() == null ? 600 : window.upperSeconds();
            var basis = json.createObjectNode().put("lowerSecondsPerLeg", lower).put("upperSecondsPerLeg", upper)
                    .put("wideSampleCount", samples.size()).put("defaultOrder", true);
            long legs = target.index() + 1L;
            result.put(target.parcelId(), new Estimate(target.version(), BeijingTime.fromDatabase(now), target.index(),
                    BeijingTime.fromDatabase(now.plusSeconds(lower * legs)),
                    BeijingTime.fromDatabase(now.plusSeconds(upper * legs)), "AVAILABLE",
                    window.from() == null ? "DEFAULT" : window.level(), basis, target.tripId(), target.networkId()));
        }
        return result;
    }

    // All write callers hold the delivery_trip row before touching ETA tables.
    void replaceEstimates(long tripId, long networkId, long version, LocalDateTime now) {
        invalidate(tripId, now);
        var pending = jdbc.sql(PENDING_PARCELS + " AND s.trip_id = :trip ORDER BY s.stop_no, i.parcel_id").param("trip", tripId)
                .query((row, index) -> new Target(row.getInt(1), row.getObject(2, Long.class),
                        row.getBoolean(3), row.getLong(4))).list();
        if (pending.isEmpty()) {
            return;
        }

        var history = history(tripId, networkId, now, false).stream().map(HistorySample::value).toList();
        // Capture what the database actually let this calculation see. A later reader cannot
        // infer commit visibility from completed_at, which is a business timestamp.
        var calibration = history(tripId, networkId, now, true);
        var calculatedAt = BeijingTime.now();
        var replayHistory = json.valueToTree(calibration);
        Long replaySnapshotId = null;
        int lastStop = 0;
        int remainingStops = -1;
        EtaDistribution.Window window = null;
        for (var target : pending) {
            if (target.stopNo() != lastStop) {
                lastStop = target.stopNo();
                remainingStops++;
                window = EtaDistribution.estimate(calculatedAt, target.areaId(), target.multiParcel(), remainingStops, history);
            }
            var basis = json.createObjectNode().put("stopNo", lastStop).put("remainingStops", remainingStops)
                    .put("beijingBucketStartHour", EtaDistribution.bucketStartHour(calculatedAt.getHour()))
                    .put("multiParcelStop", target.multiParcel())
                    .put("narrowSampleCount", window.narrowCount()).put("wideSampleCount", window.wideCount())
                    .put("lowerSecondsPerLeg", window.lowerSeconds()).put("upperSecondsPerLeg", window.upperSeconds());
            if (replaySnapshotId == null) {
                basis.set("replayHistory", replayHistory);
            } else {
                basis.put("replaySnapshotId", replaySnapshotId);
            }
            if (target.areaId() != null) {
                basis.put("areaId", target.areaId().toString());
            }
            var insert = jdbc.sql("""
                    INSERT INTO eta_estimate (trip_id, route_version, parcel_id, calculated_at, remaining_stops,
                                              eta_from, eta_until, availability_status, fallback_level, basis_json)
                    VALUES (:trip, :version, :parcel, :now, :remaining, :from, :until, :status, :fallback, :basis)
                    """).param("trip", tripId).param("version", version).param("parcel", target.parcelId())
                    .param("now", calculatedAt).param("remaining", remainingStops)
                    .param("from", window.from() == null ? null : window.from().toLocalDateTime())
                    .param("until", window.until() == null ? null : window.until().toLocalDateTime())
                    .param("status", window.from() == null ? "UNAVAILABLE" : "AVAILABLE")
                    .param("fallback", window.level()).param("basis", json.writeValueAsString(basis));
            if (replaySnapshotId == null) {
                var key = new GeneratedKeyHolder();
                insert.update(key, "id");
                replaySnapshotId = key.getKey().longValue();
            } else {
                insert.update();
            }
        }
        events.publishEvent(new ReplaySnapshotWritten(tripId, replaySnapshotId));
    }

    private List<HistorySample> history(long tripId, long networkId, LocalDateTime now, boolean calibration) {
        return jdbc.sql("""
                SELECT s.area_id, HOUR(TIMESTAMPADD(SECOND, -s.segment_seconds, s.completed_at)) AS departure_hour,
                       s.multi_parcel, s.segment_seconds, t.id, DATE(t.opened_at)
                FROM trip_stop s JOIN delivery_trip t ON t.id = s.trip_id
                WHERE t.origin_unit_id = :unit AND s.trip_id <> :trip AND s.segment_seconds IS NOT NULL
                  AND s.completed_at >= :since AND s.completed_at <= :now
                """ + (calibration ? """
                  AND s.confirmed_at <= s.completed_at
                  AND t.opened_at <= s.confirmed_at
                  AND GREATEST(t.opened_at, s.completed_at) < (
                      SELECT DATE(held_out.opened_at) FROM delivery_trip held_out WHERE held_out.id = :trip
                  )
                """ : "") + """
                ORDER BY s.completed_at DESC, s.trip_id DESC, s.route_version DESC, s.stop_no DESC
                LIMIT 1000
                """).param("unit", networkId).param("trip", tripId).param("since", now.minusDays(30)).param("now", now)
                .query((row, index) -> new HistorySample(row.getLong(5), row.getObject(6, LocalDate.class),
                        new EtaDistribution.Sample(row.getObject(1, Long.class),
                                EtaDistribution.bucketStartHour(row.getInt(2)), row.getBoolean(3), row.getInt(4))))
                .list();
    }

    record HistorySample(long tripId, LocalDate tripDate, EtaDistribution.Sample value) {}
    record ReplaySnapshotWritten(long tripId, long estimateId) {}

    // Internal read for a caller that has already authorized the parcel. Eligibility and route version share one snapshot.
    public List<RemainingStop> remainingStops(long tripId, long routeVersion, long parcelId) {
        return jdbc.sql("""
                WITH pending AS (
                """ + PENDING_PARCELS + """
                    AND s.trip_id = :trip AND s.route_version = :version
                )
                SELECT DISTINCT stop_no, longitude, latitude FROM pending
                WHERE stop_no <= (SELECT stop_no FROM pending WHERE parcel_id = :parcel)
                ORDER BY stop_no
                """).param("trip", tripId).param("version", routeVersion).param("parcel", parcelId)
                .query((row, index) -> new RemainingStop(row.getInt("stop_no"), TripRoutes.coordinates(
                        row.getObject("longitude", Double.class), row.getObject("latitude", Double.class)))).list();
    }

    public record RemainingStop(int stopNo, TripRoutes.Coordinates coordinates) {}

    public Optional<Estimate> current(long tripId, long parcelId) {
        return findCurrent(parcelId, tripId);
    }

    public Optional<Estimate> currentForAuthorizedParcel(long parcelId) {
        return findCurrent(parcelId, null);
    }

    Map<Long, Estimate> currentForAuthorizedParcels(List<Long> parcelIds) {
        var result = new HashMap<Long, Estimate>();
        jdbc.sql(currentEstimatesSql() + " WHERE e.active_parcel_id IN (:parcels)")
                .param("parcels", parcelIds).query(row -> {
                    result.put(row.getLong("parcel_id"), readEstimate(row));
                });
        return result;
    }

    private Optional<Estimate> findCurrent(long parcelId, Long tripId) {
        return jdbc.sql(currentEstimatesSql() + " WHERE e.active_parcel_id = :parcel"
                        + (tripId == null ? "" : " AND e.trip_id = :trip"))
                .params(tripId == null ? Map.of("parcel", parcelId)
                        : Map.of("parcel", parcelId, "trip", tripId))
                .query((row, index) -> readEstimate(row)).optional();
    }

    private static String currentEstimatesSql() {
        return """
                SELECT e.route_version, e.calculated_at, e.remaining_stops, e.eta_from, e.eta_until,
                       e.availability_status, e.fallback_level,
                       JSON_REMOVE(e.basis_json, '$.replayHistory', '$.replaySnapshotId', '$.replayAt',
                                   '$.replayRoadSignal') AS basis_json,
                       e.trip_id, pending.network_id, e.parcel_id
                FROM eta_estimate e
                JOIN (
                """ + PENDING_PARCELS + """
                ) pending ON pending.parcel_id = e.parcel_id AND pending.trip_id = e.trip_id
                    AND pending.route_version = e.route_version
                """;
    }

    private Estimate readEstimate(ResultSet row) throws SQLException {
        return new Estimate(row.getLong("route_version"),
                BeijingTime.fromDatabase(row.getObject("calculated_at", LocalDateTime.class)),
                row.getInt("remaining_stops"), asBeijing(row.getObject("eta_from", LocalDateTime.class)),
                asBeijing(row.getObject("eta_until", LocalDateTime.class)), row.getString("availability_status"),
                row.getString("fallback_level"), json.readTree(row.getString("basis_json")),
                row.getLong("trip_id"), row.getLong("network_id"));
    }

    private static OffsetDateTime asBeijing(LocalDateTime time) {
        return time == null ? null : BeijingTime.fromDatabase(time);
    }

    private record Target(int stopNo, Long areaId, boolean multiParcel, long parcelId) {}
    private record DefaultTarget(long parcelId, long tripId, long networkId, Long areaId, long version, int index) {}
    private record Stop(long version, int number, String state) {}
    record RefreshRequested(long tripId) {}

    public record Estimate(long routeVersion, OffsetDateTime calculatedAt, int remainingStops, OffsetDateTime from,
                           OffsetDateTime until, String status, String fallbackLevel, JsonNode basis,
                           long tripId, long networkId) {}
}

@Service
class EtaRefresh {
    private static final Logger log = LoggerFactory.getLogger(EtaRefresh.class);
    private final EtaRecalculation recalculation;

    private final TaskExecutor executor;

    EtaRefresh(EtaRecalculation recalculation, @Qualifier("applicationTaskExecutor") TaskExecutor executor) {
        this.recalculation = recalculation;
        this.executor = executor;
    }

    @TransactionalEventListener
    void afterFulfillment(TripEta.RefreshRequested event) {
        try {
            executor.execute(() -> refresh(event.tripId()));
        } catch (RuntimeException failure) {
            log.error("Could not schedule ETA refresh for trip {}", event.tripId(), failure);
        }
    }

    @TransactionalEventListener
    void afterSnapshotWritten(TripEta.ReplaySnapshotWritten event) {
        try {
            recalculation.markReplayPoint(event);
        } catch (RuntimeException failure) {
            log.error("Could not record committed ETA replay point for trip {}", event.tripId(), failure);
        }
    }

    private void refresh(long tripId) {
        try {
            recalculation.refresh(tripId);
        } catch (RuntimeException failure) {
            // Fulfillment already committed and invalidated the old rows.
            log.error("ETA refresh failed for trip {}", tripId, failure);
        }
    }
}

@Service
class EtaRecalculation {
    private final JdbcClient jdbc;
    private final TripEta eta;

    EtaRecalculation(JdbcClient jdbc, TripEta eta) {
        this.jdbc = jdbc;
        this.eta = eta;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void markReplayPoint(TripEta.ReplaySnapshotWritten event) {
        // A route written by the calculation transaction only becomes eligible for replay after
        // commit. Under the trip lock, mark it only if nothing has superseded that calculation.
        jdbc.sql("SELECT id FROM delivery_trip WHERE id = :trip FOR UPDATE")
                .param("trip", event.tripId()).query(Long.class).single();
        jdbc.sql("""
                UPDATE eta_estimate SET basis_json = JSON_SET(basis_json, '$.replayAt', CAST(:at AS CHAR))
                WHERE id = :estimate AND trip_id = :trip AND superseded_at IS NULL
                """).param("estimate", event.estimateId()).param("trip", event.tripId())
                .param("at", BeijingTime.now()).update();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void refresh(long tripId) {
        jdbc.sql("""
                SELECT origin_unit_id, route_version FROM delivery_trip WHERE id = :trip AND status = 'OPEN' FOR UPDATE
                """).param("trip", tripId)
                .query((row, i) -> new Route(row.getLong(1), row.getLong(2))).optional()
                .ifPresent(route -> eta.replaceEstimates(tripId, route.unitId(), route.version(), BeijingTime.now()));
    }

    private record Route(long unitId, long version) {}
}

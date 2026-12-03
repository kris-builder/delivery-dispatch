package org.example.delivery.eta;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class EtaReplay {
    private static final int BASELINE_SECONDS = 180;
    private static final int BASELINE_HALF_WIDTH = 60;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    EtaReplay(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // Internal read-only query. The Beijing opening date assigns an entire trip to one cohort,
    // including predictions made after midnight before that trip closes.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    public Report evaluate(long networkId, LocalDate holdoutDate) {
        var points = jdbc.sql("""
                SELECT e.id, e.trip_id, e.parcel_id, e.route_version, e.calculated_at, e.remaining_stops,
                       CAST(e.basis_json->>'$.areaId' AS SIGNED) AS area_id,
                       e.basis_json->>'$.multiParcelStop' = 'true' AS multi_parcel,
                       CAST(COALESCE(e.basis_json->>'$.replayAt', snapshot.basis_json->>'$.replayAt')
                           AS DATETIME(6)) AS replay_at,
                       COALESCE(e.basis_json->'$.replayHistory', snapshot.basis_json->'$.replayHistory') AS history,
                       tp.id AS membership_id, tp.outcome, closed.event_type, closed.occurred_at AS closed_at,
                       r.completed_at AS delivered_at
                FROM delivery_trip t
                JOIN eta_estimate e ON e.trip_id = t.id
                LEFT JOIN eta_estimate snapshot ON snapshot.id = CAST(e.basis_json->>'$.replaySnapshotId' AS UNSIGNED)
                  AND snapshot.trip_id = e.trip_id AND snapshot.route_version = e.route_version
                  AND snapshot.calculated_at = e.calculated_at
                LEFT JOIN LATERAL (
                    SELECT candidate.id, candidate.outcome, candidate.closed_event_id
                    FROM trip_parcel candidate
                    JOIN parcel_event received ON received.id = candidate.received_event_id
                    WHERE candidate.trip_id = e.trip_id AND candidate.parcel_id = e.parcel_id
                      AND received.occurred_at <= e.calculated_at
                    ORDER BY received.occurred_at DESC, candidate.id DESC LIMIT 1
                ) tp ON TRUE
                LEFT JOIN parcel_event closed ON closed.id = tp.closed_event_id AND closed.parcel_id = e.parcel_id
                LEFT JOIN delivery_result r ON r.event_id = closed.id AND r.parcel_id = e.parcel_id
                  AND r.kind = 'DELIVERED_TO_RECIPIENT'
                  AND NOT EXISTS (SELECT 1 FROM delivery_result newer WHERE newer.supersedes_result_id = r.id)
                WHERE t.origin_unit_id = :network AND t.opened_at >= :start AND t.opened_at < :end
                ORDER BY e.calculated_at, e.trip_id, e.route_version, e.parcel_id, e.id
                """).param("network", networkId).param("start", holdoutDate.atStartOfDay())
                .param("end", holdoutDate.plusDays(1).atStartOfDay())
                .query((row, index) -> {
                    var replayAt = row.getObject("replay_at", LocalDateTime.class);
                    var at = replayAt == null ? row.getObject("calculated_at", LocalDateTime.class) : replayAt;
                    var storedHistory = row.getString("history");
                    var history = replayAt == null || storedHistory == null ? null : json.readTree(storedHistory);
                    var closedAt = row.getObject("closed_at", LocalDateTime.class);
                    var deliveredAt = row.getObject("delivered_at", LocalDateTime.class);
                    var bucket = classify(history, row.getObject("membership_id", Long.class), at, closedAt,
                            row.getString("outcome"), row.getString("event_type"), deliveredAt);
                    return point(row.getLong("id"), row.getLong("trip_id"), row.getLong("parcel_id"),
                            row.getLong("route_version"), at, row.getInt("remaining_stops"),
                            row.getObject("area_id", Long.class), row.getBoolean("multi_parcel"), history, bucket, deliveredAt);
                }).list();

        var counts = new EnumMap<Bucket, Long>(Bucket.class);
        for (var bucket : Bucket.values()) {
            counts.put(bucket, points.stream().filter(point -> point.bucket() == bucket).count());
        }
        return new Report(networkId, holdoutDate, List.copyOf(points), Collections.unmodifiableMap(counts),
                metrics(points, Point::baseline), metrics(points, Point::dynamic));
    }

    private static Bucket classify(JsonNode history, Long membership, LocalDateTime at, LocalDateTime closedAt,
                                   String outcome, String eventType, LocalDateTime deliveredAt) {
        if (history == null || !history.isArray() || membership == null) {
            return Bucket.MISSING_DATA;
        }
        if (outcome == null && closedAt == null) {
            // DELIVERY_FAILED records an attempt and leaves the trip membership open until receipt.
            return Bucket.UNDELIVERED;
        }
        if (closedAt == null || closedAt.isBefore(at) || outcome == null) {
            return Bucket.MISSING_DATA;
        }
        return switch (outcome) {
            case "LOAD_RETURNED" -> "COURIER_LOAD_RETURNED".equals(eventType)
                    ? Bucket.RETURNED : Bucket.MISSING_DATA;
            case "STATION_RETURN_RECEIVED" -> "STATION_RETURN_RECEIVED".equals(eventType)
                    ? Bucket.RETURNED : Bucket.MISSING_DATA;
            case "DELIVERED_TO_RECIPIENT" -> "DELIVERED_TO_RECIPIENT".equals(eventType)
                    && deliveredAt != null && !deliveredAt.isBefore(at) ? Bucket.DELIVERED : Bucket.MISSING_DATA;
            default -> Bucket.MISSING_DATA;
        };
    }

    private Point point(long id, long trip, long parcel, long version, LocalDateTime at, int remaining,
                        Long area, boolean multiParcel, JsonNode history, Bucket bucket, LocalDateTime deliveredAt) {
        var t0 = BeijingTime.fromDatabase(at);
        var actual = bucket == Bucket.DELIVERED ? BeijingTime.fromDatabase(deliveredAt) : null;
        long legs = remaining + 1L;
        var baseline = new Prediction(t0.plusSeconds(legs * (BASELINE_SECONDS - BASELINE_HALF_WIDTH)),
                t0.plusSeconds(legs * (BASELINE_SECONDS + BASELINE_HALF_WIDTH)));

        if (history == null || !history.isArray()) {
            return new Point(id, trip, parcel, version, t0, remaining, List.of(), 0, bucket, actual, baseline, null);
        }
        var calibration = json.convertValue(history,
                new TypeReference<List<TripEta.HistorySample>>() {});
        var trips = calibration.stream().map(sample -> new CalibrationTrip(sample.tripId(), sample.tripDate()))
                .distinct().toList();
        var window = EtaDistribution.estimate(at, area, multiParcel, remaining,
                calibration.stream().map(TripEta.HistorySample::value).toList());
        var dynamic = window.from() == null ? null : new Prediction(window.from(), window.until());
        return new Point(id, trip, parcel, version, t0, remaining, trips, calibration.size(), bucket, actual,
                baseline, dynamic);
    }

    private static Metrics metrics(List<Point> points, Function<Point, Prediction> model) {
        int available = 0;
        int scored = 0;
        int covered = 0;
        double error = 0;
        double width = 0;
        for (var point : points) {
            var prediction = model.apply(point);
            if (prediction == null) {
                continue;
            }
            available++;
            if (point.bucket() != Bucket.DELIVERED) {
                continue;
            }
            scored++;
            var actual = point.deliveredAt();
            error += seconds(Duration.between(prediction.midpoint(), actual).abs());
            width += seconds(Duration.between(prediction.from(), prediction.until()));
            if (!actual.isBefore(prediction.from()) && !actual.isAfter(prediction.until())) {
                covered++;
            }
        }
        return new Metrics(available, scored, scored == 0 ? null : error / scored,
                scored == 0 ? null : (double) covered / scored, scored == 0 ? null : width / scored,
                points.isEmpty() ? null : (double) available / points.size());
    }

    private static double seconds(Duration duration) {
        return duration.toSeconds() + duration.toNanosPart() / 1_000_000_000.0;
    }

    public enum Bucket { DELIVERED, UNDELIVERED, RETURNED, MISSING_DATA }

    public record Report(long networkId, LocalDate holdoutDate, List<Point> points, Map<Bucket, Long> buckets,
                         Metrics baseline, Metrics dynamic) {}
    public record Point(long estimateId, long tripId, long parcelId, long routeVersion, OffsetDateTime at,
                        int remainingStops, List<CalibrationTrip> calibrationTrips, int calibrationSamples,
                        Bucket bucket, OffsetDateTime deliveredAt, Prediction baseline, Prediction dynamic) {}
    public record CalibrationTrip(long id, LocalDate date) {}
    public record Prediction(OffsetDateTime from, OffsetDateTime until) {
        public OffsetDateTime midpoint() {
            return from.plus(Duration.between(from, until).dividedBy(2));
        }
    }
    public record Metrics(int available, int scored, Double maeSeconds, Double coverageRate,
                          Double averageWidthSeconds, Double availabilityRatio) {}
}

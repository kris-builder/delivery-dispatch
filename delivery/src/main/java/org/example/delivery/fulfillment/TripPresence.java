package org.example.delivery.fulfillment;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
class TripPresence {
    private static final Logger log = LoggerFactory.getLogger(TripPresence.class);
    private static final Duration FUTURE_TOLERANCE = Duration.ofSeconds(30);
    private static final DefaultRedisScript<Long> UPDATE = new DefaultRedisScript<>("""
            local now = redis.call('TIME')
            local nowMs = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            local captured = tonumber(ARGV[1])
            if tonumber(ARGV[2]) <= nowMs then return -1 end
            local previous = redis.call('GET', KEYS[1])
            if previous and tonumber(cjson.decode(previous).captureMillis) >= captured then return 0 end
            redis.call('SET', KEYS[1], ARGV[3], 'PXAT', ARGV[2])
            return 1
            """, Long.class);

    private final JdbcClient jdbc;
    private final CourierPickups pickups;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Duration ttl;
    private final String keyPrefix;

    TripPresence(JdbcClient jdbc, CourierPickups pickups, StringRedisTemplate redis, ObjectMapper json,
                 @Value("${delivery.presence.ttl:5m}") Duration ttl,
                 @Value("${delivery.presence.key-prefix:delivery:presence:}") String keyPrefix) {
        if (ttl.toMillis() <= 0 || keyPrefix.isBlank()) {
            throw new IllegalArgumentException("Presence TTL and key prefix must be configured");
        }
        this.jdbc = jdbc;
        this.pickups = pickups;
        this.redis = redis;
        this.json = json;
        this.ttl = ttl;
        this.keyPrefix = keyPrefix;
    }

    ReportResult report(EmployeePrincipal actor, long tripId, Sample sample) {
        var received = Instant.now();
        long worker = pickups.requireNetworkCourier(actor);
        boolean open = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM delivery_trip
                    WHERE id = :trip AND origin_unit_id = :unit AND active_worker_id = :worker AND status = 'OPEN'
                )
                """).param("trip", tripId).param("unit", actor.unitId()).param("worker", worker)
                .query(Boolean.class).single();
        if (!open) {
            throw notFound("TRIP_NOT_FOUND", "未找到本人开放的配送趟次。");
        }
        if (sample.longitude() == null || !Double.isFinite(sample.longitude())
                || sample.longitude() < -180 || sample.longitude() > 180
                || sample.latitude() == null || !Double.isFinite(sample.latitude())
                || sample.latitude() < -90 || sample.latitude() > 90
                || sample.accuracyMeters() == null || !Double.isFinite(sample.accuracyMeters())
                || sample.accuracyMeters() < 0 || !"WGS84".equals(sample.coordinateSystem())
                || sample.capturedAt() == null || sample.capturedAt().toInstant().isAfter(received.plus(FUTURE_TOLERANCE))) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_POSITION", "请检查定位坐标、精度和采集时间。");
        }
        var captured = sample.capturedAt().toInstant();
        if (!captured.isAfter(received.minus(ttl))) {
            return new ReportResult(ReportStatus.EXPIRED);
        }
        var captureMillis = captured.toEpochMilli();
        var expires = Instant.ofEpochMilli(captureMillis).plus(ttl);
        var point = new Point(sample.longitude(), sample.latitude(), sample.accuracyMeters(),
                sample.coordinateSystem(), beijing(Instant.ofEpochMilli(captureMillis)), beijing(received), beijing(expires));
        try {
            long result = redis.execute(UPDATE, List.of(key(tripId)), Long.toString(captureMillis),
                    Long.toString(expires.toEpochMilli()), json.writeValueAsString(new StoredPoint(captureMillis, point)));
            return new ReportResult(result == 1 ? ReportStatus.STORED
                    : result == 0 ? ReportStatus.NOT_NEWER : ReportStatus.EXPIRED);
        } catch (DataAccessException ex) {
            log.debug("Trip position write unavailable ({})", ex.getClass().getSimpleName());
            throw new ApiProblems.Failure(HttpStatus.SERVICE_UNAVAILABLE, "POSITION_UNAVAILABLE", "位置暂时无法上报，请稍后重试。");
        }
    }

    View find(EmployeePrincipal actor, long parcelId) {
        InboundBatches.requireNetworkStaff(actor, false);
        var trip = currentTrip(actor.unitId(), parcelId);
        if (trip.id() == null) {
            return new View(ViewStatus.NOT_IN_DELIVERY, null, null);
        }
        Point point;
        try {
            var value = redis.opsForValue().get(key(trip.id()));
            point = value == null ? null : json.readValue(value, StoredPoint.class).point();
        } catch (DataAccessException | tools.jackson.core.JacksonException ex) {
            log.debug("Trip position read unavailable ({})", ex.getClass().getSimpleName());
            point = null;
        }
        // Fulfillment may have committed while Redis was being read.
        var current = currentTrip(actor.unitId(), parcelId);
        if (current.id() == null) {
            return new View(ViewStatus.NOT_IN_DELIVERY, null, null);
        }
        if (!Objects.equals(trip.id(), current.id()) || point == null || !point.expiresAt().toInstant().isAfter(Instant.now())) {
            return new View(ViewStatus.UNAVAILABLE, current.courierName(), null);
        }
        return new View(ViewStatus.AVAILABLE, current.courierName(), point);
    }

    private ActiveTrip currentTrip(long unit, long parcelId) {
        return jdbc.sql("""
                SELECT t.id AS trip_id, w.display_name
                FROM parcel p
                LEFT JOIN trip_parcel tp ON tp.active_parcel_id = p.id AND p.stage = 'OUT_FOR_DELIVERY'
                LEFT JOIN delivery_trip t ON t.id = tp.trip_id AND t.origin_unit_id = p.network_id
                    AND t.status = 'OPEN' AND p.holder_kind = 'WORKER' AND p.holder_worker_id = t.worker_id
                LEFT JOIN worker_profile w ON w.id = t.worker_id
                WHERE p.id = :parcel AND p.network_id = :unit
                """).param("parcel", parcelId).param("unit", unit)
                .query((row, index) -> new ActiveTrip(row.getObject("trip_id", Long.class), row.getString("display_name")))
                .optional().orElseThrow(() -> notFound("RESOURCE_NOT_FOUND", "本网点查不到该运单。"));
    }

    private String key(long tripId) {
        return keyPrefix + tripId;
    }

    private static OffsetDateTime beijing(Instant instant) {
        return BeijingTime.fromDatabase(BeijingTime.forDatabase(instant));
    }

    private static ApiProblems.Failure notFound(String code, String message) {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, code, message);
    }

    enum ReportStatus { STORED, NOT_NEWER, EXPIRED }
    enum ViewStatus { AVAILABLE, UNAVAILABLE, NOT_IN_DELIVERY }
    record Sample(Double longitude, Double latitude, Double accuracyMeters, String coordinateSystem, OffsetDateTime capturedAt) {}
    record Point(double longitude, double latitude, double accuracyMeters, String coordinateSystem,
                 OffsetDateTime capturedAt, OffsetDateTime receivedAt, OffsetDateTime expiresAt) {}
    record ReportResult(ReportStatus status) {}
    record View(ViewStatus status, String courierName, Point position) {}
    private record StoredPoint(long captureMillis, Point point) {}
    private record ActiveTrip(Long id, String courierName) {}
}

package org.example.delivery.fulfillment;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.example.delivery.eta.TripEta;
import org.example.delivery.eta.TripRoutes.Coordinates;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class TripPresence {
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
    private final TripEta eta;
    private final AmapDirections maps;
    private final Duration ttl;
    private final String keyPrefix;

    TripPresence(JdbcClient jdbc, CourierPickups pickups, StringRedisTemplate redis, ObjectMapper json,
                 TripEta eta, AmapDirections maps,
                 @Value("${delivery.presence.ttl:5m}") Duration ttl,
                 @Value("${delivery.presence.key-prefix:delivery:presence:}") String keyPrefix) {
        if (ttl.toMillis() <= 0 || keyPrefix.isBlank()) {
            throw new IllegalArgumentException("Presence TTL and key prefix must be configured");
        }
        this.jdbc = jdbc;
        this.pickups = pickups;
        this.redis = redis;
        this.json = json;
        this.eta = eta;
        this.maps = maps;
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

    View find(EmployeePrincipal actor, long parcelId, boolean details) {
        InboundBatches.requireNetworkStaff(actor, false);
        var before = snapshot(actor.unitId(), parcelId);
        if (!details || before.point() == null || !maps.configured()) {
            return before.view(null);
        }
        var address = maps.address(before.point().coordinates());
        var after = snapshot(actor.unitId(), parcelId);
        return after.view(before.samePosition(after) ? address : null);
    }

    RouteView route(EmployeePrincipal actor, long parcelId) {
        InboundBatches.requireNetworkStaff(actor, false);
        return route(actor.unitId(), parcelId);
    }

    // The caller has already authorized access. Only timing data crosses into ETA.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public EtaRoadSignal etaRoadSignal(long networkId, long parcelId) {
        RouteView view;
        try {
            view = route(networkId, parcelId);
        } catch (ApiProblems.Failure ex) {
            if ("RESOURCE_NOT_FOUND".equals(ex.code())) {
                return null;
            }
            throw ex;
        }
        if (view.route() == null) {
            return null;
        }
        var road = view.route();
        return new EtaRoadSignal(road.tripId(), Long.parseLong(road.routeVersion()), view.progress().remainingStops(),
                road.roadSeconds(), road.capturedAt(), road.calculatedAt(), view.progress().position().expiresAt());
    }

    private RouteView route(long networkId, long parcelId) {
        var before = snapshot(networkId, parcelId);
        if (before.stops().isEmpty()) {
            return new RouteView(before.view(null), RouteStatus.NO_CONFIRMED_STOP, null);
        }
        if (before.point() == null) {
            return new RouteView(before.view(null), RouteStatus.NO_POSITION, null);
        }
        if (!maps.configured() || before.stops().stream().anyMatch(stop -> stop.coordinates() == null)) {
            return new RouteView(before.view(null), RouteStatus.MAP_UNAVAILABLE, null);
        }
        var points = new ArrayList<Coordinates>();
        points.add(before.point().coordinates());
        before.stops().forEach(stop -> points.add(stop.coordinates()));
        var cost = maps.route(points);
        var calculatedAt = BeijingTime.fromDatabase(BeijingTime.now());
        var after = snapshot(networkId, parcelId);
        if (!before.samePosition(after) || before.trip().version() != after.trip().version()
                || !before.stops().equals(after.stops())) {
            return new RouteView(after.view(null), RouteStatus.STALE, null);
        }
        if (cost == null) {
            return new RouteView(after.view(null), RouteStatus.MAP_UNAVAILABLE, null);
        }
        return new RouteView(after.view(null), RouteStatus.AVAILABLE,
                new RoadEstimate(after.trip().id(), Long.toString(after.trip().version()), calculatedAt, after.point().capturedAt(),
                        cost.meters(), cost.seconds()));
    }

    private Snapshot snapshot(long networkId, long parcelId) {
        var trip = currentTrip(networkId, parcelId);
        if (trip.id() == null) {
            return new Snapshot(trip, null, List.of());
        }
        var point = latestPoint(trip.id());
        // Read committed fulfillment again after Redis and use only the current stop version.
        var current = currentTrip(networkId, parcelId);
        if (current.id() == null) {
            return new Snapshot(current, null, List.of());
        }
        var stops = current.version() == 0 ? List.<TripEta.RemainingStop>of()
                : eta.remainingStops(current.id(), current.version(), parcelId);
        if (!Objects.equals(trip.id(), current.id()) || point == null
                || !point.expiresAt().toInstant().isAfter(Instant.now())) {
            point = null;
        }
        return new Snapshot(current, point, stops);
    }

    private Point latestPoint(long tripId) {
        try {
            var value = redis.opsForValue().get(key(tripId));
            return value == null ? null : json.readValue(value, StoredPoint.class).point();
        } catch (DataAccessException | tools.jackson.core.JacksonException ex) {
            log.debug("Trip position read unavailable ({})", ex.getClass().getSimpleName());
            return null;
        }
    }

    private ActiveTrip currentTrip(long unit, long parcelId) {
        return jdbc.sql("""
                SELECT t.id AS trip_id, w.display_name, t.route_version
                FROM parcel p
                LEFT JOIN trip_parcel tp ON tp.active_parcel_id = p.id AND p.stage = 'OUT_FOR_DELIVERY'
                LEFT JOIN delivery_trip t ON t.id = tp.trip_id AND t.origin_unit_id = p.network_id
                    AND t.status = 'OPEN' AND p.holder_kind = 'WORKER' AND p.holder_worker_id = t.worker_id
                LEFT JOIN worker_profile w ON w.id = t.worker_id
                WHERE p.id = :parcel AND p.network_id = :unit
                """).param("parcel", parcelId).param("unit", unit)
                .query((row, index) -> new ActiveTrip(row.getObject("trip_id", Long.class), row.getString("display_name"), row.getLong("route_version")))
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
                 OffsetDateTime capturedAt, OffsetDateTime receivedAt, OffsetDateTime expiresAt) {
        Coordinates coordinates() { return new Coordinates(longitude, latitude); }
    }
    record ReportResult(ReportStatus status) {}
    enum RouteStatus { AVAILABLE, NO_CONFIRMED_STOP, NO_POSITION, MAP_UNAVAILABLE, STALE }
    record View(ViewStatus status, String courierName, Point position, Integer remainingStops, String nearbyAddress) {}
    record RouteView(View progress, RouteStatus routeStatus, RoadEstimate route) {}
    record RoadEstimate(@com.fasterxml.jackson.annotation.JsonIgnore long tripId, String routeVersion,
                        OffsetDateTime calculatedAt, OffsetDateTime capturedAt,
                        long distanceMeters, long roadSeconds) {}
    public record EtaRoadSignal(long tripId, long routeVersion, int remainingStops, long travelDurationSeconds,
                                OffsetDateTime positionCapturedAt, OffsetDateTime calculatedAt,
                                OffsetDateTime expiresAt) {}
    private record StoredPoint(long captureMillis, Point point) {}
    private record ActiveTrip(Long id, String courierName, long version) {}

    private record Snapshot(ActiveTrip trip, Point point, List<TripEta.RemainingStop> stops) {
        View view(String address) {
            ViewStatus status = trip.id() == null ? ViewStatus.NOT_IN_DELIVERY
                    : point == null ? ViewStatus.UNAVAILABLE : ViewStatus.AVAILABLE;
            return new View(status, trip.courierName(), point, stops.isEmpty() ? null : stops.size() - 1, address);
        }

        boolean samePosition(Snapshot other) {
            return Objects.equals(trip.id(), other.trip.id()) && Objects.equals(point, other.point);
        }
    }
}

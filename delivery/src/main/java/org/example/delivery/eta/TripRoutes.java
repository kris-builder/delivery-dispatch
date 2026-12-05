package org.example.delivery.eta;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.example.delivery.fulfillment.CourierPickups;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class TripRoutes {
    private final JdbcClient jdbc;
    private final CourierPickups pickups;
    private final OperationReceipts operations;
    private final TripEta eta;
    private final ObjectMapper json;

    TripRoutes(JdbcClient jdbc, CourierPickups pickups, OperationReceipts operations, TripEta eta, ObjectMapper json) {
        this.jdbc = jdbc;
        this.pickups = pickups;
        this.operations = operations;
        this.eta = eta;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RouteView current(EmployeePrincipal employee, long tripId) {
        long worker = pickups.requireNetworkCourier(employee);
        String version = jdbc.sql("""
                SELECT route_version FROM delivery_trip
                WHERE id = :trip AND origin_unit_id = :unit AND worker_id = :worker AND status = 'OPEN'
                """).param("trip", tripId).param("unit", employee.unitId()).param("worker", worker)
                .query(String.class).optional().orElseThrow(TripRoutes::missingTrip);

        var items = jdbc.sql("""
                SELECT s.stop_no, s.display_name, s.state, s.longitude, s.latitude, p.id, p.waybill_no
                FROM trip_parcel tp
                JOIN parcel p ON p.id = tp.active_parcel_id
                LEFT JOIN trip_stop_item i ON i.trip_id = tp.trip_id AND i.route_version = :version AND i.parcel_id = p.id
                LEFT JOIN trip_stop s ON s.trip_id = i.trip_id AND s.route_version = i.route_version
                    AND s.stop_no = i.stop_no
                WHERE tp.trip_id = :trip AND p.network_id = :unit AND p.stage = 'OUT_FOR_DELIVERY'
                  AND p.holder_kind = 'WORKER' AND p.holder_worker_id = :worker
                ORDER BY s.stop_no, p.id
                """)
                .param("version", version).param("trip", tripId).param("unit", employee.unitId()).param("worker", worker)
                .query((row, index) -> new RouteItem(row.getInt("stop_no"), row.getString("display_name"),
                        row.getString("state"), coordinates(row.getObject("longitude", Double.class),
                                row.getObject("latitude", Double.class)),
                        new RouteParcel(row.getString("id"), row.getString("waybill_no")))).list();
        var stops = new LinkedHashMap<Integer, RouteStop>();
        var unassigned = new ArrayList<RouteParcel>();
        for (var item : items) {
            if (item.number() == 0) {
                unassigned.add(item.parcel());
            } else {
                stops.computeIfAbsent(item.number(), number ->
                        new RouteStop(number, item.name(), item.state(), item.coordinates(), new ArrayList<>()))
                        .parcels().add(item.parcel());
            }
        }
        return new RouteView(version, List.copyOf(stops.values()), unassigned);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RouteChange confirm(EmployeePrincipal employee, long tripId, long expectedRouteVersion,
                               List<StopRequest> stops, String key) {
        long worker = pickups.requireNetworkCourier(employee);
        requireOwnedTrip(employee, worker, tripId);
        var parcelStops = validate(stops);
        var operation = reserve(employee, "TRIP_ROUTE_CONFIRM", key, new Confirmation(tripId, expectedRouteVersion, stops));
        if (operation.result() != null) {
            return json.readValue(operation.result(), RouteChange.class);
        }

        var areas = new HashMap<Long, Long>();
        // FK checks on trip_stop_item also lock the parcel parent. Take those locks before worker/trip.
        for (long parcel : parcelStops.keySet()) {
            var area = jdbc.sql("""
                    SELECT address_area_id FROM parcel WHERE id = :parcel AND network_id = :unit FOR UPDATE
                    """).param("parcel", parcel).param("unit", employee.unitId())
                    .query((row, i) -> new Area(row.getObject(1, Long.class))).optional()
                    .orElseThrow(TripRoutes::parcelConflict);
            areas.put(parcel, area.id());
        }
        lockRoute(employee, worker, tripId, expectedRouteVersion);

        var eligible = jdbc.sql("""
                SELECT p.id FROM trip_parcel tp
                JOIN parcel p ON p.id = tp.active_parcel_id
                WHERE tp.trip_id = :trip AND p.network_id = :unit AND p.stage = 'OUT_FOR_DELIVERY'
                  AND p.holder_kind = 'WORKER' AND p.holder_worker_id = :worker
                """).param("trip", tripId).param("unit", employee.unitId()).param("worker", worker)
                .query(Long.class).set();
        if (!eligible.containsAll(parcelStops.keySet())) {
            throw parcelConflict();
        }

        long version = Math.incrementExact(expectedRouteVersion);
        LocalDateTime now = BeijingTime.now();
        jdbc.sql("UPDATE delivery_trip SET route_version = :version WHERE id = :trip")
                .param("version", version).param("trip", tripId).update();
        for (int index = 0; index < stops.size(); index++) {
            var stop = stops.get(index);
            var coordinates = stop.coordinates();
            Long firstArea = areas.get(stop.parcelIds().getFirst());
            Long area = stop.parcelIds().stream().allMatch(parcel -> Objects.equals(areas.get(parcel), firstArea))
                    ? firstArea : null;
            jdbc.sql("""
                    INSERT INTO trip_stop (trip_id, route_version, stop_no, display_name, confirmed_at, area_id, multi_parcel,
                                           longitude, latitude)
                    VALUES (:trip, :version, :stop, :name, :now, :area, :multi, :longitude, :latitude)
                    """).param("trip", tripId).param("version", version).param("stop", index + 1)
                    .param("name", stop.displayName()).param("now", now).param("area", area)
                    .param("multi", stop.parcelIds().size() > 1)
                    .param("longitude", coordinates == null ? null : coordinates.longitude())
                    .param("latitude", coordinates == null ? null : coordinates.latitude()).update();
        }
        for (var item : parcelStops.entrySet()) {
            jdbc.sql("""
                    INSERT INTO trip_stop_item (trip_id, route_version, stop_no, parcel_id)
                    VALUES (:trip, :version, :stop, :parcel)
                    """).param("trip", tripId).param("version", version)
                    .param("stop", item.getValue()).param("parcel", item.getKey()).update();
        }
        eta.replaceEstimates(tripId, employee.unitId(), version, now);
        var result = new RouteChange(version);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RouteChange skip(EmployeePrincipal employee, long tripId, long expectedRouteVersion, int stopNo, String key) {
        long worker = pickups.requireNetworkCourier(employee);
        requireOwnedTrip(employee, worker, tripId);
        var operation = reserve(employee, "TRIP_ROUTE_SKIP", key, new Skip(tripId, expectedRouteVersion, stopNo));
        if (operation.result() != null) {
            return json.readValue(operation.result(), RouteChange.class);
        }
        lockRoute(employee, worker, tripId, expectedRouteVersion);
        int updated = jdbc.sql("""
                UPDATE trip_stop SET state = 'SKIPPED'
                WHERE trip_id = :trip AND route_version = :version AND stop_no = :stop AND state = 'PENDING'
                """).param("trip", tripId).param("version", expectedRouteVersion).param("stop", stopNo).update();
        if (updated != 1) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "STOP_STATE_CONFLICT", "停靠站点当前无法跳过。");
        }
        var now = BeijingTime.now();
        eta.replaceEstimates(tripId, employee.unitId(), expectedRouteVersion, now);
        var result = new RouteChange(expectedRouteVersion);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private OperationReceipts.StoredOperation reserve(EmployeePrincipal employee, String command, String key,
                                                       Object fingerprint) {
        OperationReceipts.requireOperationKey(key);
        return operations.reserveOperation(employee.accountId(), command, key,
                OperationReceipts.hash(json.writeValueAsBytes(fingerprint)));
    }

    private void requireOwnedTrip(EmployeePrincipal employee, long worker, long tripId) {
        boolean owned = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM delivery_trip WHERE id = :trip AND origin_unit_id = :unit AND worker_id = :worker)
                """).param("trip", tripId).param("unit", employee.unitId()).param("worker", worker)
                .query(Boolean.class).single();
        if (!owned) {
            throw missingTrip();
        }
    }

    private void lockRoute(EmployeePrincipal employee, long worker, long tripId, long expectedVersion) {
        jdbc.sql("SELECT id FROM worker_profile WHERE id = :worker FOR UPDATE")
                .param("worker", worker).query(Long.class).single();
        pickups.requireNetworkCourier(employee);
        var version = jdbc.sql("""
                SELECT route_version FROM delivery_trip
                WHERE id = :trip AND origin_unit_id = :unit AND worker_id = :worker AND status = 'OPEN'
                FOR UPDATE
                """).param("trip", tripId).param("unit", employee.unitId()).param("worker", worker)
                .query(Long.class).optional();
        if (version.isEmpty() || version.orElseThrow() != expectedVersion) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "ROUTE_VERSION_CONFLICT", "趟次或停靠顺序已变化，请刷新后再试。");
        }
    }

    private static Map<Long, Integer> validate(List<StopRequest> stops) {
        if (stops == null || stops.isEmpty()) {
            throw invalidRoute();
        }
        var parcelStops = new TreeMap<Long, Integer>();
        for (int index = 0; index < stops.size(); index++) {
            var stop = stops.get(index);
            if (stop == null || stop.displayName() == null || stop.displayName().isBlank()
                    || stop.displayName().codePointCount(0, stop.displayName().length()) > 128
                    || stop.parcelIds() == null || stop.parcelIds().isEmpty()
                    || (stop.coordinates() != null && !stop.coordinates().valid())) {
                throw invalidRoute();
            }
            for (Long parcel : stop.parcelIds()) {
                if (parcel == null || parcel <= 0 || parcelStops.putIfAbsent(parcel, index + 1) != null) {
                    throw invalidRoute();
                }
            }
        }
        return parcelStops;
    }

    private static ApiProblems.Failure missingTrip() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可操作的趟次。");
    }

    private static ApiProblems.Failure invalidRoute() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_ROUTE", "请提供有效且运单不重复的停靠顺序。");
    }

    private static ApiProblems.Failure parcelConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "ROUTE_PARCEL_CONFLICT", "停靠顺序包含本趟不可配送的包裹。");
    }

    static Coordinates coordinates(Double longitude, Double latitude) {
        return longitude == null || latitude == null ? null : new Coordinates(longitude, latitude);
    }

    private record RouteItem(int number, String name, String state, Coordinates coordinates, RouteParcel parcel) {}
    public record RouteView(String routeVersion, List<RouteStop> stops, List<RouteParcel> unassigned) {}
    public record RouteStop(int stopNo, String displayName, String state, Coordinates coordinates, List<RouteParcel> parcels) {}
    public record RouteParcel(String parcelId, String waybillNo) {}

    private record Area(Long id) {}
    private record Confirmation(long tripId, long expectedRouteVersion, List<StopRequest> stops) {}
    private record Skip(long tripId, long expectedRouteVersion, int stopNo) {}
    public record StopRequest(String displayName, List<Long> parcelIds,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Coordinates coordinates) {
        public StopRequest(String displayName, List<Long> parcelIds) {
            this(displayName, parcelIds, null);
        }
    }
    public record Coordinates(double longitude, double latitude) {
        public boolean valid() {
            return Double.isFinite(longitude) && longitude >= -180 && longitude <= 180
                    && Double.isFinite(latitude) && latitude >= -90 && latitude <= 90;
        }
    }
    public record RouteChange(long routeVersion) {}
}

package org.example.delivery.station;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff/pickup-points")
class PickupPointGeoController {
    private static final String POINTS = """
            SELECT p.id, p.name, p.longitude, p.latitude, COALESCE(p.fence_radius_meters, 300) AS radius
            """ + TransferRoster.STATIONS + """
             AND p.longitude IS NOT NULL AND p.latitude IS NOT NULL
            """;
    private static final double REDIS_LATITUDE_LIMIT = 85.05112878;
    private static final double EARTH_RADIUS_METERS = 6372797.560856;
    // A short-lived snapshot prevents concurrent queries or coordinate changes from mixing indexes.
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SEARCH = RedisScript.of("""
            for i = 5, #ARGV, 3 do
                redis.call('GEOADD', KEYS[1], ARGV[i], ARGV[i+1], ARGV[i+2])
            end
            redis.call('EXPIRE', KEYS[1], 10)
            if ARGV[4] ~= '' then
                redis.call('GEOADD', KEYS[1], ARGV[1], ARGV[2], 'origin')
                local distance = redis.call('GEODIST', KEYS[1], 'origin', ARGV[4], 'm')
                redis.call('DEL', KEYS[1])
                return {ARGV[4], distance}
            end
            local response = {}
            for _, row in ipairs(redis.call('GEOSEARCH', KEYS[1], 'FROMLONLAT', ARGV[1], ARGV[2],
                    'BYRADIUS', ARGV[3], 'm', 'ASC', 'WITHDIST')) do
                table.insert(response, row[1])
                table.insert(response, row[2])
            end
            redis.call('DEL', KEYS[1])
            return response
            """, List.class);

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;

    PickupPointGeoController(JdbcClient jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @GetMapping("/nearest")
    StationQueries.Page<Proximity> nearest(@AuthenticationPrincipal EmployeePrincipal employee,
                                          @RequestParam("longitude") double longitude,
                                          @RequestParam("latitude") double latitude,
                                          @RequestParam("radiusMeters") double radiusMeters,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "20") int pageSize) {
        StationQueryController.requireValidPage(page, pageSize);
        validateCoordinates(longitude, latitude);
        if (!Double.isFinite(radiusMeters) || radiusMeters <= 0 || radiusMeters > 20_100_000) {
            throw invalidLocation();
        }
        var points = points(employee, null);
        var distances = distances(employee.unitId(), points, longitude, latitude, radiusMeters, "");
        var ordered = points.stream().filter(point -> distances.containsKey(point.id()))
                .map(point -> proximity(point, distances.get(point.id())))
                .filter(point -> point.distanceMeters() <= radiusMeters)
                .sorted(Comparator.comparingDouble(Proximity::distanceMeters).thenComparing(Proximity::pickupPointId))
                .toList();
        int start = (int) Math.min(ordered.size(), (page - 1L) * pageSize);
        int end = (int) Math.min(ordered.size(), (long) start + pageSize);
        return new StationQueries.Page<>(ordered.subList(start, end), page, pageSize, ordered.size());
    }

    @GetMapping("/{pickupPointId}/fence-check")
    Proximity fenceCheck(@AuthenticationPrincipal EmployeePrincipal employee,
                         @PathVariable("pickupPointId") long pickupPointId,
                         @RequestParam("longitude") double longitude, @RequestParam("latitude") double latitude) {
        validateCoordinates(longitude, latitude);
        var points = points(employee, pickupPointId);
        if (points.isEmpty()) {
            throw new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未找到可定位的驿站。");
        }
        var point = points.getFirst();
        return proximity(point, distances(employee.unitId(), points, longitude, latitude, 0, point.id()).get(point.id()));
    }

    private List<PickupPoint> points(EmployeePrincipal employee, Long id) {
        StationAccess.requireNetworkStaff(jdbc, new StationQueries.StaffContext(employee.unitId(), employee.role()), false);
        var query = jdbc.sql(POINTS + (id == null ? "" : " AND p.id = :id")).param("unit", employee.unitId());
        if (id != null) {
            query = query.param("id", id);
        }
        return query.query((row, index) -> new PickupPoint(row.getString("id"), row.getString("name"),
                row.getDouble("longitude"), row.getDouble("latitude"), row.getInt("radius"))).list();
    }

    private Map<String, Double> distances(long networkId, List<PickupPoint> points, double longitude,
                                          double latitude, double radiusMeters, String target) {
        if (points.isEmpty()) {
            return Map.of();
        }
        if (Math.abs(latitude) <= REDIS_LATITUDE_LIMIT
                && points.stream().allMatch(point -> Math.abs(point.latitude()) <= REDIS_LATITUDE_LIMIT)) {
            var arguments = new ArrayList<>(List.of(Double.toString(longitude), Double.toString(latitude),
                    Double.toString(radiusMeters + 2), target));
            for (var point : points) {
                arguments.add(Double.toString(point.longitude()));
                arguments.add(Double.toString(point.latitude()));
                arguments.add(point.id());
            }
            try {
                List<?> result = redis.execute(SEARCH, List.of("delivery:geo:network:" + networkId + ":" + UUID.randomUUID()),
                        arguments.toArray());
                if (result != null) {
                    var found = new HashMap<String, Double>();
                    for (int i = 0; i < result.size(); i += 2) {
                        found.put(result.get(i).toString(), Double.parseDouble(result.get(i + 1).toString()));
                    }
                    // Redis quantizes coordinates. Recompute near threshold values for stable fence decisions.
                    for (var point : points) {
                        found.computeIfPresent(point.id(), (id, distance) ->
                                Math.abs(distance - radiusMeters) <= 2 || Math.abs(distance - point.radius()) <= 2
                                        ? haversine(point, longitude, latitude) : distance);
                    }
                    return found;
                }
            } catch (DataAccessException unavailable) {
                // The same authorized MySQL snapshot supports the query during Redis outages.
            }
        }
        return points.stream().collect(Collectors.toMap(PickupPoint::id, point -> haversine(point, longitude, latitude)));
    }

    private static double haversine(PickupPoint point, double longitude, double latitude) {
        double halfLatitude = Math.toRadians(point.latitude() - latitude) / 2;
        double halfLongitude = Math.toRadians(point.longitude() - longitude) / 2;
        double a = Math.pow(Math.sin(halfLatitude), 2) + Math.cos(Math.toRadians(latitude))
                * Math.cos(Math.toRadians(point.latitude())) * Math.pow(Math.sin(halfLongitude), 2);
        return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(Math.min(1, a)));
    }

    private static Proximity proximity(PickupPoint point, double distance) {
        return new Proximity(point.id(), point.name(), distance, point.radius(), distance <= point.radius());
    }

    private static void validateCoordinates(double longitude, double latitude) {
        if (!Double.isFinite(longitude) || !Double.isFinite(latitude) || Math.abs(longitude) > 180 || Math.abs(latitude) > 90) {
            throw invalidLocation();
        }
    }

    private static ApiProblems.Failure invalidLocation() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_LOCATION", "坐标或查询半径超出有效范围。");
    }

    private record PickupPoint(String id, String name, double longitude, double latitude, int radius) {}
    record Proximity(String pickupPointId, String name, double distanceMeters, int fenceRadiusMeters, boolean inside) {}
}

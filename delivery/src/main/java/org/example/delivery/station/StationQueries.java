package org.example.delivery.station;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.example.delivery.time.BeijingTime;
import org.example.delivery.redis.ReadCache;
import tools.jackson.core.type.TypeReference;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class StationQueries {
    private static final String AREA_FILTER = """
            FROM delivery_area a
            LEFT JOIN area_duty d ON d.area_id = a.id
            LEFT JOIN worker_profile w ON w.id = d.worker_id
                AND w.unit_id = a.network_id AND w.kind = 'NETWORK_COURIER'
            WHERE a.network_id = :unitId AND a.active = TRUE
            """;

    private static final String ON_DUTY_FILTER = """
            FROM worker_profile w
            JOIN employee_account a ON a.worker_id = w.id AND a.status = 'ACTIVE'
            WHERE w.unit_id = :unitId AND w.kind = 'NETWORK_COURIER' AND w.active = TRUE
              AND NOT EXISTS (
                  SELECT 1
                  FROM courier_leave l
                  WHERE l.worker_id = w.id AND l.status = 'ACTIVE'
                    AND l.start_date <= :day AND l.end_date >= :day
              )
            """;

    private static final String COURIER_FILTER = """
            FROM worker_profile w
            WHERE w.unit_id = :unitId AND w.kind = 'NETWORK_COURIER' AND w.active = TRUE
              AND EXISTS (SELECT 1 FROM employee_account a WHERE a.worker_id=w.id AND a.unit_id=w.unit_id
                          AND a.role_code='NETWORK_COURIER' AND a.status='ACTIVE')
            """;

    private final JdbcClient jdbc;

    private final ReadCache cache;

    public StationQueries(JdbcClient jdbc, ReadCache cache) {
        this.cache = cache;
        this.jdbc = jdbc;
    }

    public Page<Area> areas(StaffContext staff, int page, int pageSize) {
        String scope = staff == null ? null : cache.scope("areas:" + staff.unitId());
        StationAccess.requireNetworkStaff(jdbc, staff, false);
        return cache.read(scope, "list:" + page + ":" + pageSize, new TypeReference<Page<Area>>() {},
                () -> Optional.of(loadAreas(staff, page, pageSize)), result -> result.items().isEmpty()).orElseThrow();
    }

    private Page<Area> loadAreas(StaffContext staff, int page, int pageSize) {
        return queryPage(
                "SELECT a.id AS id, a.code, a.name, a.active, w.id AS worker_id, w.display_name ",
                AREA_FILTER, Map.of("unitId", staff.unitId()), page, pageSize,
                (row, rowNumber) -> {
                    String workerId = row.getString("worker_id");
                    Worker regularWorker = workerId == null ? null : new Worker(workerId, row.getString("display_name"));
                    return new Area(row.getString("id"), row.getString("code"), row.getString("name"),
                            row.getBoolean("active"), regularWorker);
                });
    }

    public Page<Worker> onDutyWorkers(StaffContext staff, Instant at, int page, int pageSize) {
        return queryOnDutyWorkers(staff, at, page, pageSize);
    }

    public Page<Worker> couriersForScheduling(StaffContext staff, int page, int pageSize) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        return queryPage("SELECT w.id, w.display_name ", COURIER_FILTER, Map.of("unitId", staff.unitId()),
                page, pageSize, (row, rowNumber) -> new Worker(row.getString("id"), row.getString("display_name")));
    }

    /** 当日生效请假名册（覆盖所选业务日的 ACTIVE 请假），供出勤面板标记与取消。 */
    public java.util.List<Leave> leavesCovering(StaffContext staff, Instant at) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        LocalDate day = BeijingTime.forDatabase(at).toLocalDate();
        return jdbc.sql("""
                SELECT l.id, l.worker_id, w.display_name, l.start_date, l.end_date, l.reason, l.version
                FROM courier_leave l
                JOIN worker_profile w ON w.id = l.worker_id
                WHERE l.unit_id = :unitId AND l.status = 'ACTIVE'
                  AND l.start_date <= :day AND l.end_date >= :day
                ORDER BY l.worker_id, l.id
                """).param("unitId", staff.unitId()).param("day", day)
                .query((row, i) -> new Leave(row.getString("id"), row.getString("worker_id"),
                        row.getString("display_name"), row.getObject("start_date", LocalDate.class),
                        row.getObject("end_date", LocalDate.class), row.getString("reason"),
                        row.getString("version"))).list();
    }

    /** 当日片区替班列表。 */
    public java.util.List<Substitute> substitutesAt(StaffContext staff, Instant at) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        LocalDate day = BeijingTime.forDatabase(at).toLocalDate();
        return jdbc.sql("""
                SELECT s.area_id, a.name AS area_name, s.worker_id, w.display_name
                FROM area_substitute s
                JOIN delivery_area a ON a.id = s.area_id
                JOIN worker_profile w ON w.id = s.worker_id
                WHERE s.unit_id = :unitId AND s.service_date = :day
                ORDER BY s.area_id
                """).param("unitId", staff.unitId()).param("day", day)
                .query((row, i) -> new Substitute(row.getString("area_id"), row.getString("area_name"),
                        row.getString("worker_id"), row.getString("display_name"))).list();
    }

    private Page<Worker> queryOnDutyWorkers(StaffContext staff, Instant at, int page, int pageSize) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        LocalDate day = BeijingTime.forDatabase(at).toLocalDate();
        return queryPage("SELECT w.id, w.display_name ", ON_DUTY_FILTER,
                Map.of("unitId", staff.unitId(), "day", day), page, pageSize,
                (row, rowNumber) -> new Worker(row.getString("id"), row.getString("display_name")));
    }

    private <T> Page<T> queryPage(String select, String filter, Map<String, ?> parameters,
            int page, int pageSize, RowMapper<T> mapper) {
        return queryPage(select, filter, parameters, page, pageSize, "id", mapper);
    }

    <T> Page<T> queryPage(String select, String filter, Map<String, ?> parameters,
            int page, int pageSize, String orderBy, RowMapper<T> mapper) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("page must be positive and pageSize must be between 1 and 100");
        }
        long offset = (page - 1L) * pageSize;
        long total = jdbc.sql("SELECT COUNT(*) " + filter).params(parameters).query(Long.class).single();
        List<T> items = offset >= total ? List.of() : jdbc.sql(select + filter + " ORDER BY " + orderBy + " LIMIT :limit OFFSET :offset")
                .params(parameters).param("limit", pageSize).param("offset", offset).query(mapper).list();
        return new Page<>(items, page, pageSize, total);
    }

    /** The authenticated role and unit resolved by the server before it invokes these queries. */
    public record StaffContext(long unitId, String roleCode) {}

    public record Page<T>(List<T> items, int page, int pageSize, long total) {}

    public record Area(String id, String code, String name, boolean active, Worker regularWorker) {}

    public record Worker(String id, String displayName) {}

    public record Leave(String id, String workerId, String displayName, LocalDate startDate,
                        LocalDate endDate, String reason, String version) {}

    public record Substitute(String areaId, String areaName, String workerId, String displayName) {}
}

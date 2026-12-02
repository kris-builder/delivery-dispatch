package org.example.delivery.station;

import java.util.Map;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.StationQueries.Page;
import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.web.ApiProblems;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TransferRoster {
    private static final String STATIONS = """
            FROM org_unit s JOIN pickup_point p ON p.site_unit_id = s.id
            JOIN delivery_area a ON a.id = p.area_id AND a.network_id = :unit AND a.active
            WHERE s.parent_id = :unit AND s.kind = 'PICKUP_STATION' AND s.active
              AND p.network_id = :unit AND p.kind = 'PICKUP_STATION' AND p.active
            """;
    private static final String DRIVERS = """
            FROM worker_profile w WHERE w.unit_id = :unit AND w.kind = 'TRANSFER_DRIVER' AND w.active
            """;
    private static final RowMapper<Station> STATION = (row, index) -> new Station(
            row.getString("id"), row.getString("code"), row.getString("name"), row.getString("point_id"),
            row.getString("area_id"), row.getString("address"));
    private static final RowMapper<Driver> DRIVER = (row, index) -> new Driver(
            row.getString("id"), row.getString("worker_no"), row.getString("display_name"));

    private final JdbcClient jdbc;
    private final StationQueries queries;

    TransferRoster(JdbcClient jdbc, StationQueries queries) {
        this.jdbc = jdbc;
        this.queries = queries;
    }

    public void requireDispatcher(EmployeePrincipal employee) {
        StationAccess.requireNetworkStaff(jdbc, new StaffContext(employee.unitId(), employee.role()), true);
    }

    @Transactional(readOnly = true)
    public Page<Station> stations(EmployeePrincipal employee, int page, int size) {
        requireDispatcher(employee);
        return queries.queryPage("SELECT s.id, s.code, s.name, p.id AS point_id, p.area_id, p.address ", STATIONS,
                Map.of("unit", employee.unitId()), page, size, "s.id, p.id", STATION);
    }

    @Transactional(readOnly = true)
    public Page<Driver> drivers(EmployeePrincipal employee, int page, int size) {
        requireDispatcher(employee);
        return queries.queryPage("SELECT w.id, w.worker_no, w.display_name ", DRIVERS,
                Map.of("unit", employee.unitId()), page, size, "w.id", DRIVER);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Station registerStation(EmployeePrincipal employee, StationInput input) {
        requireDispatcher(employee);
        long unit = employee.unitId();
        long area = number(input.areaId(), false);
        String address = required(input.address(), 512);
        var key = new GeneratedKeyHolder();
        Station station;
        if (input.stationId() == null) {
            String code = required(input.code(), 32);
            String name = required(input.name(), 128);
            try {
                jdbc.sql("""
                        INSERT INTO org_unit (kind, parent_id, code, name, timezone)
                        VALUES ('PICKUP_STATION', :unit, :code, :name, 'Asia/Shanghai')
                        """).param("unit", unit).param("code", code).param("name", name).update(key, "id");
            } catch (DuplicateKeyException duplicate) {
                throw conflict("驿站编码已被使用。");
            }
            station = new Station(key.getKey().toString(), code, name, null, input.areaId(), address);
        } else {
            long id = number(input.stationId(), false);
            if (input.code() != null || input.name() != null) {
                throw invalid();
            }
            station = jdbc.sql("""
                    SELECT id, code, name FROM org_unit
                    WHERE id = :id AND parent_id = :unit AND kind = 'PICKUP_STATION' AND active FOR UPDATE
                    """).param("id", id).param("unit", unit).query((row, index) -> new Station(row.getString("id"),
                    row.getString("code"), row.getString("name"), null, input.areaId(), address))
                    .optional().orElseThrow(TransferRoster::notFound);
            if (jdbc.sql("SELECT id FROM pickup_point WHERE site_unit_id = :id AND kind = 'PICKUP_STATION' LIMIT 1")
                    .param("id", id).query(Long.class).optional().isPresent()) {
                throw conflict("该驿站已登记自取点。");
            }
        }
        jdbc.sql("SELECT id FROM delivery_area WHERE id = :id AND network_id = :unit AND active FOR SHARE")
                .param("id", area).param("unit", unit).query(Long.class).optional()
                .orElseThrow(TransferRoster::notFound);
        key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO pickup_point (network_id, site_unit_id, area_id, kind, name, address)
                VALUES (:unit, :site, :area, 'PICKUP_STATION', :name, :address)
                """).param("unit", unit).param("site", station.id()).param("area", area)
                .param("name", station.name()).param("address", address).update(key, "id");
        return new Station(station.id(), station.code(), station.name(), key.getKey().toString(),
                Long.toString(area), address);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Driver registerDriver(EmployeePrincipal employee, DriverInput input) {
        requireDispatcher(employee);
        String workerNo = required(input.workerNo(), 64);
        String name = required(input.displayName(), 128);
        var key = new GeneratedKeyHolder();
        try {
            jdbc.sql("""
                    INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                    VALUES (:unit, :number, 'TRANSFER_DRIVER', :name)
                    """).param("unit", employee.unitId()).param("number", workerNo)
                    .param("name", name).update(key, "id");
        } catch (DuplicateKeyException duplicate) {
            throw conflict("本网点已使用该人员编号。");
        }
        return new Driver(key.getKey().toString(), workerNo, name);
    }

    public void requireStationPoint(long unit, long station, long point) {
        jdbc.sql("SELECT p.id " + STATIONS + " AND s.id = :station AND p.id = :point FOR SHARE")
                .param("unit", unit).param("station", station).param("point", point).query(Long.class)
                .optional().orElseThrow(TransferRoster::notFound);
    }

    public void requireDriver(long unit, long driver) {
        jdbc.sql("SELECT w.id " + DRIVERS + " AND w.id = :id FOR SHARE")
                .param("unit", unit).param("id", driver).query(Long.class).optional()
                .orElseThrow(TransferRoster::notFound);
    }

    public static long number(String input, boolean allowZero) {
        if (input != null && input.matches("[0-9]{1,19}")) {
            try {
                long value = Long.parseLong(input);
                if (value > 0 || allowZero) {
                    return value;
                }
            } catch (NumberFormatException ignored) {
                // Report the same request error as for other invalid identifiers.
            }
        }
        throw invalid();
    }

    private static String required(String input, int limit) {
        if (input == null || input.isBlank() || input.strip().length() > limit) {
            throw invalid();
        }
        return input.strip();
    }

    private static ApiProblems.Failure invalid() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请核对标识和必填资料。");
    }

    private static ApiProblems.Failure conflict(String detail) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "TRANSFER_ROSTER_CONFLICT", detail);
    }

    public static ApiProblems.Failure notFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未找到本网点可用的资源。");
    }

    public record StationInput(String stationId, String code, String name, String areaId, String address) {}
    public record DriverInput(String workerNo, String displayName) {}
    public record Station(String id, String code, String name, String pickupPointId, String areaId, String address) {}
    public record Driver(String id, String workerNo, String displayName) {}
}

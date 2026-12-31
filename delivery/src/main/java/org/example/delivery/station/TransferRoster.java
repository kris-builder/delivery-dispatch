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
    static final String STATIONS = """
            FROM org_unit s
            JOIN delivery_area a ON a.id = s.station_area_id AND a.network_id = :unit AND a.active
            WHERE s.parent_id = :unit AND s.kind = 'PICKUP_STATION' AND s.active
              AND s.station_pickup_active
            """;
    private static final RowMapper<Station> STATION = (row, index) -> new Station(
            row.getString("id"), row.getString("code"), row.getString("name"), row.getString("point_id"),
            row.getString("area_id"), row.getString("address"));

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
        return queries.queryPage("SELECT s.id, s.code, s.name, COALESCE(CAST(s.legacy_point_id AS CHAR),CONCAT('station:',s.id)) AS point_id, s.station_area_id AS area_id, s.station_address AS address ", STATIONS,
                Map.of("unit", employee.unitId()), page, size, "s.id", STATION);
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
            if (jdbc.sql("SELECT id FROM org_unit WHERE id = :id AND station_area_id IS NOT NULL")
                    .param("id", id).query(Long.class).optional().isPresent()) {
                throw conflict("该驿站已登记自取点。");
            }
        }
        jdbc.sql("SELECT id FROM delivery_area WHERE id = :id AND network_id = :unit AND active FOR SHARE")
                .param("id", area).param("unit", unit).query(Long.class).optional()
                .orElseThrow(TransferRoster::notFound);
        int changed = jdbc.sql("""
                UPDATE org_unit SET station_area_id=:area, station_pickup_name=:name, station_address=:address, station_pickup_active=TRUE
                WHERE id=:site AND parent_id=:unit AND station_area_id IS NULL
                """).param("unit", unit).param("site", station.id()).param("area", area)
                .param("name", station.name()).param("address", address).update();
        if (changed != 1) throw conflict("Station is already configured.");
        return new Station(station.id(), station.code(), station.name(), "station:" + station.id(),
                Long.toString(area), address);
    }

    public String requireStation(long unit, long station, long actualStation) {
        if (station != actualStation) throw notFound();
        return jdbc.sql("SELECT COALESCE(CAST(s.legacy_point_id AS CHAR),CONCAT('station:',s.id)) " +
                        STATIONS + " AND s.id = :station FOR SHARE")
                .param("unit", unit).param("station", station).query(String.class)
                .optional().orElseThrow(TransferRoster::notFound);
    }

    /** Old numeric point aliases and new station-prefixed aliases are disjoint. */
    public void requirePublicPoint(long unit, long station, String pointAlias) {
        if (!requireStation(unit, station, station).equals(pointAlias)) throw notFound();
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
    public record Station(String id, String code, String name, String pickupPointId, String areaId, String address) {}
}

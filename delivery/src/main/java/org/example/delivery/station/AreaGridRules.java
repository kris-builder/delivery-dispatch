package org.example.delivery.station;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.example.delivery.fulfillment.InboundAreaMatcher.Area;
import org.example.delivery.redis.ReadCache;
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
import tools.jackson.core.type.TypeReference;

@Service
@Transactional(readOnly = true)
class AreaGridRules {
    private static final Pattern BRAND_CODE = Pattern.compile("[A-Z0-9][A-Z0-9_-]{0,31}");
    private static final Pattern GRID_CODE = Pattern.compile("[A-Za-z0-9]+(?:-[A-Za-z0-9]+-[A-Za-z0-9]+)?");
    private static final String RULES = """
            SELECT r.id, r.brand_code, r.grid_code, r.area_id, a.name AS area_name, a.active AS area_active, r.active
            FROM area_grid_rule r JOIN delivery_area a ON a.id = r.area_id AND a.network_id = r.network_id
            WHERE r.network_id = :network
            """;
    private static final RowMapper<Rule> RULE_MAPPER = (row, index) -> new Rule(row.getString("id"),
            row.getString("brand_code"), row.getString("grid_code"), row.getString("area_id"),
            row.getString("area_name"), row.getBoolean("area_active"), row.getBoolean("active"));

    private final JdbcClient jdbc;
    private final ReadCache cache;

    AreaGridRules(JdbcClient jdbc, ReadCache cache) {
        this.jdbc = jdbc;
        this.cache = cache;
    }

    public Page<Rule> list(StaffContext staff, int page, int pageSize) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        long total = jdbc.sql("SELECT COUNT(*) FROM area_grid_rule WHERE network_id = :network")
                .param("network", staff.unitId()).query(Long.class).single();
        long offset = (page - 1L) * pageSize;
        List<Rule> items = offset >= total ? List.of() : jdbc.sql(RULES + " ORDER BY r.id LIMIT :size OFFSET :offset")
                .param("network", staff.unitId()).param("size", pageSize).param("offset", offset)
                .query(RULE_MAPPER).list();
        return new Page<>(items, page, pageSize, total);
    }

    public Rule get(StaffContext staff, long id) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        return readRule(staff.unitId(), id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Rule create(StaffContext staff, long actorId, String brandCode, String gridCode, long areaId) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        String brand = brandKey(brandCode);
        if (!brand.isEmpty() && !BRAND_CODE.matcher(brand).matches()) {
            throw invalid("品牌编码须由字母、数字、连字符或下划线组成，最多 32 个字符。");
        }
        String grid = gridCode == null ? "" : gridCode.strip();
        if (grid.length() > 32 || !GRID_CODE.matcher(grid).matches()) {
            throw invalid("请填写完整三段码或末段片区码，最多 32 个字符。");
        }
        StationAccess.requireActiveArea(jdbc, staff.unitId(), areaId);
        var key = new GeneratedKeyHolder();
        try {
            jdbc.sql("""
                    INSERT INTO area_grid_rule (network_id, brand_code, grid_code, area_id, updated_by)
                    VALUES (:network, :brand, :grid, :area, :actor)
                    """).param("network", staff.unitId()).param("brand", brand.isEmpty() ? null : brand)
                    .param("grid", grid).param("area", areaId).param("actor", actorId).update(key, "id");
        } catch (DuplicateKeyException duplicate) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "AREA_GRID_RULE_CONFLICT", "该品牌和三段码已有规则，请修改原规则。");
        }
        cache.invalidateAfterCommit("areas:" + staff.unitId());
        return readRule(staff.unitId(), Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Rule change(StaffContext staff, long actorId, long id, Long targetArea, boolean active) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        long oldArea = jdbc.sql("""
                SELECT area_id FROM area_grid_rule WHERE network_id = :network AND id = :id FOR UPDATE
                """).param("network", staff.unitId()).param("id", id).query(Long.class).optional()
                .orElseThrow(AreaGridRules::notFound);
        long areaId = targetArea == null ? oldArea : targetArea;
        if (active || areaId != oldArea) {
            StationAccess.requireActiveArea(jdbc, staff.unitId(), areaId);
        }
        jdbc.sql("""
                UPDATE area_grid_rule SET area_id = :area, active = :active, updated_by = :actor
                WHERE network_id = :network AND id = :id
                """).param("area", areaId).param("active", active).param("actor", actorId)
                .param("network", staff.unitId()).param("id", id).update();
        cache.invalidateAfterCommit("areas:" + staff.unitId());
        return readRule(staff.unitId(), id);
    }

    Optional<Area> match(long network, String scope, String brandCode, String grid) {
        String brand = brandKey(brandCode);
        return cache.read(scope, "grid-match:" + brand.length() + ":" + brand + grid, new TypeReference<Area>() {},
                () -> loadMatch(network, brandCode, grid), area -> false);
    }

    Optional<Area> loadMatch(long network, String brandCode, String grid) {
        String tail = grid.substring(grid.lastIndexOf('-') + 1);
        return jdbc.sql("""
                SELECT a.id, a.name
                FROM area_grid_rule r JOIN delivery_area a ON a.id = r.area_id AND a.network_id = r.network_id
                WHERE r.network_id = :network AND r.active = TRUE AND a.active = TRUE
                  AND r.grid_code IN (:grid, :tail) AND r.brand_key IN (:brand, '')
                ORDER BY (r.grid_code = :grid) DESC, (r.brand_code IS NOT NULL) DESC
                LIMIT 1
                """).param("network", network).param("brand", brandKey(brandCode)).param("grid", grid).param("tail", tail)
                .query((row, index) -> new Area(row.getLong("id"), row.getString("name"))).optional();
    }

    private Rule readRule(long network, long id) {
        return jdbc.sql(RULES + " AND r.id = :id").param("network", network).param("id", id)
                .query(RULE_MAPPER).optional().orElseThrow(AreaGridRules::notFound);
    }

    private static String brandKey(String brand) {
        return brand == null ? "" : brand.strip().toUpperCase(Locale.ROOT);
    }

    private static ApiProblems.Failure invalid(String message) {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    private static ApiProblems.Failure notFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "AREA_GRID_RULE_NOT_FOUND", "本网点找不到这条三段码规则。");
    }

    record Rule(String id, String brandCode, String gridCode, String areaId, String areaName,
                boolean areaActive, boolean active) {}
}

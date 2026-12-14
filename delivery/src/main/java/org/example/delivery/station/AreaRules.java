package org.example.delivery.station;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.example.delivery.fulfillment.InboundAreaMatcher;
import org.example.delivery.station.StationQueries.Page;
import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.web.ApiProblems;
import org.example.delivery.redis.ReadCache;
import tools.jackson.core.type.TypeReference;
import org.springframework.context.annotation.Fallback;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Fallback
@Transactional(readOnly = true)
public class AreaRules implements InboundAreaMatcher {
    private static final Pattern ADDRESS_WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern COMMUNITY_SUFFIX = Pattern.compile("(?:小区|第?[0-9０-９零〇一二三四五六七八九十百]+期)+$");
    private static final String RULES = """
            SELECT r.id, r.street, r.community, r.area_id, a.name AS area_name, a.active AS area_active, r.active
            FROM area_rule r
            LEFT JOIN delivery_area a ON a.id = r.area_id AND a.network_id = r.network_id
            WHERE r.network_id = :network
            """;
    private static final String ACTIVE_AREA = """
            SELECT a.id, a.name FROM delivery_area a
            WHERE a.network_id = :network AND a.id = :area AND a.active = TRUE
            """;
    private static final RowMapper<Rule> RULE_MAPPER = (row, index) -> new Rule(row.getString("id"),
            row.getString("street"), row.getString("community"), row.getString("area_id"),
            row.getString("area_name"), row.getBoolean("area_active"), row.getBoolean("active"));

    private final JdbcClient jdbc;

    private final ReadCache cache;
    private final AreaGridRules grids;

    AreaRules(JdbcClient jdbc, ReadCache cache, AreaGridRules grids) {
        this.cache = cache;
        this.jdbc = jdbc;
        this.grids = grids;
    }

    public Page<Rule> list(StaffContext staff, int page, int pageSize) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        String scope = cache.scope("areas:" + staff.unitId());
        return cache.read(scope, "rules:" + page + ":" + pageSize, new TypeReference<Page<Rule>>() {},
                () -> Optional.of(loadRules(staff, page, pageSize)), result -> result.items().isEmpty()).orElseThrow();
    }

    private Page<Rule> loadRules(StaffContext staff, int page, int pageSize) {
        long total = jdbc.sql("SELECT COUNT(*) FROM area_rule WHERE network_id = :network")
                .param("network", staff.unitId()).query(Long.class).single();
        long offset = (page - 1L) * pageSize;
        List<Rule> items = offset >= total ? List.of() : jdbc.sql(RULES + " ORDER BY r.id LIMIT :size OFFSET :offset")
                .param("network", staff.unitId()).param("size", pageSize).param("offset", offset)
                .query(RULE_MAPPER).list();
        return new Page<>(items, page, pageSize, total);
    }

    public Rule get(StaffContext staff, long id) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        String scope = cache.scope("areas:" + staff.unitId());
        return cache.read(scope, "rule:" + id, new TypeReference<Rule>() {},
                () -> findRule(staff.unitId(), id), rule -> false).orElseThrow(AreaRules::ruleNotFound);
    }

    @Transactional
    public Rule create(StaffContext staff, long actorId, String street, String community, long areaId) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        String streetKey = addressPart(street);
        String communityKey = addressPart(community);
        StationAccess.requireActiveArea(jdbc, staff.unitId(), areaId);
        var key = new GeneratedKeyHolder();
        try {
            jdbc.sql("""
                    INSERT INTO area_rule (network_id, street, community, area_id, updated_by)
                    VALUES (:network, :street, :community, :area, :actor)
                    """).param("network", staff.unitId()).param("street", streetKey)
                    .param("community", communityKey).param("area", areaId).param("actor", actorId)
                    .update(key, "id");
        } catch (DuplicateKeyException duplicate) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "AREA_RULE_CONFLICT", "该街道和小区已有规则，请在原规则上修改。");
        }
        cache.invalidateAfterCommit("areas:" + staff.unitId());
        return readRule(staff.unitId(), Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional
    public Rule change(StaffContext staff, long actorId, long ruleId, long areaId, boolean active) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        long oldArea = jdbc.sql("""
                SELECT area_id FROM area_rule WHERE network_id = :network AND id = :id FOR UPDATE
                """).param("network", staff.unitId()).param("id", ruleId).query(Long.class).optional()
                .orElseThrow(AreaRules::ruleNotFound);
        if (active || oldArea != areaId) {
            StationAccess.requireActiveArea(jdbc, staff.unitId(), areaId);
        }
        jdbc.sql("""
                UPDATE area_rule SET area_id = :area, active = :active, updated_by = :actor
                WHERE network_id = :network AND id = :id
                """).param("area", areaId).param("active", active).param("actor", actorId)
                .param("network", staff.unitId()).param("id", ruleId).update();
        cache.invalidateAfterCommit("areas:" + staff.unitId());
        return readRule(staff.unitId(), ruleId);
    }

    /** The caller supplies the network from its trusted context. */
    public Optional<Area> findActiveArea(long networkId, long areaId) {
        return jdbc.sql(ACTIVE_AREA).param("network", networkId).param("area", areaId)
                .query((row, index) -> new Area(row.getLong("id"), row.getString("name"))).optional();
    }

    @Override
    public Match match(long networkId, String brandCode, String gridCode, String street, String community) {
        String grid = gridCode == null ? "" : gridCode.strip();
        String scope = cache.scope("areas:" + networkId);
        if (!grid.isEmpty()) {
            var mapped = grids.match(networkId, scope, brandCode, grid);
            if (mapped.isPresent()) {
                var live = findActiveArea(networkId, mapped.get().id())
                        .or(() -> grids.loadMatch(networkId, brandCode, grid));
                if (live.isPresent()) {
                    return new Match(live.get(), null);
                }
            }
        }
        String streetKey = removeAddressWhitespace(street);
        String communityKey = normalizeCommunity(community);
        if (streetKey.isEmpty() || communityKey.isEmpty()) {
            return new Match(null, PendingReason.MISSING_ADDRESS);
        }
        String key = "address-match:" + streetKey.length() + ":" + streetKey + communityKey;
        var matched = cache.read(scope, key, new TypeReference<Match>() {},
                () -> Optional.of(matchAddress(networkId, streetKey, communityKey)),
                candidate -> candidate.area() == null).orElseThrow();
        if (matched.area() == null) {
            return matched;
        }
        // A target may have been disabled outside the rule maintenance endpoints.
        return findActiveArea(networkId, matched.area().id()).map(area -> new Match(area, null))
                .orElseGet(() -> matchAddress(networkId, streetKey, communityKey));
    }

    private Match matchAddress(long network, String street, String community) {
        var rules = jdbc.sql("""
                SELECT r.community, a.id, a.name, a.active AS area_active
                FROM area_rule r JOIN delivery_area a ON a.id = r.area_id AND a.network_id = r.network_id
                WHERE r.network_id = :network AND r.active = TRUE
                  AND REGEXP_REPLACE(r.street, '[[:space:]]+', '') COLLATE utf8mb4_0900_bin = :street
                """).param("network", network).param("street", street)
                .query((row, index) -> new AddressCandidate(row.getString("community"), row.getBoolean("area_active")
                        ? new Area(row.getLong("id"), row.getString("name")) : null)).list();
        var communityAreas = new HashSet<Area>();
        var streetAreas = new HashSet<Area>();
        boolean knownCommunity = false;
        for (var rule : rules) {
            boolean sameCommunity = community.equals(normalizeCommunity(rule.community()));
            knownCommunity |= sameCommunity;
            if (rule.area() != null) {
                streetAreas.add(rule.area());
                if (sameCommunity) {
                    communityAreas.add(rule.area());
                }
            }
        }
        if (communityAreas.size() == 1) {
            return new Match(communityAreas.iterator().next(), null);
        }
        if (streetAreas.size() == 1) {
            return new Match(streetAreas.iterator().next(), null);
        }
        return new Match(null, knownCommunity ? PendingReason.MATCH_UNCONFIRMED : PendingReason.NO_EFFECTIVE_RULE);
    }

    private static String removeAddressWhitespace(String value) {
        return value == null ? "" : ADDRESS_WHITESPACE.matcher(value).replaceAll("");
    }

    private static String normalizeCommunity(String value) {
        return COMMUNITY_SUFFIX.matcher(removeAddressWhitespace(value)).replaceFirst("");
    }

    private Rule readRule(long network, long id) {
        return findRule(network, id).orElseThrow(AreaRules::ruleNotFound);
    }

    private Optional<Rule> findRule(long network, long id) {
        return jdbc.sql(RULES + " AND r.id = :id").param("network", network).param("id", id)
                .query(RULE_MAPPER).optional();
    }

    private static String addressPart(String value) {
        if (value == null || value.isBlank() || value.strip().length() > 128) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "街道和小区均须填写，最多 128 个字符。");
        }
        return value.strip();
    }

    private static ApiProblems.Failure ruleNotFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "AREA_RULE_NOT_FOUND", "本网点找不到这条地址规则。");
    }

    public record Rule(String id, String street, String community, String areaId, String areaName,
                       boolean areaActive, boolean active) {}
    private record AddressCandidate(String community, Area area) {}
}

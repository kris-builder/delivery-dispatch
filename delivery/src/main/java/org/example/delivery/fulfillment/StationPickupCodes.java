package org.example.delivery.fulfillment;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;

import org.example.delivery.station.TransferRoster;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class StationPickupCodes {
    private static final int CODE_SPACE = 1_000_000;
    private static final String ACTIVE_CODES = """
            FROM pickup_point pt
            JOIN delivery_result r ON r.actual_point_id = pt.id
            JOIN parcel p ON p.id = r.parcel_id AND p.network_id = pt.network_id AND p.holder_point_id = pt.id
            JOIN parcel_authorization a ON a.parcel_id = p.id AND a.kind = 'STATION_TRANSFER' AND a.status = 'USED'
                AND a.unit_id = p.network_id AND a.target_unit_id = pt.site_unit_id
            JOIN transfer_item i ON i.id = a.transfer_item_id
            WHERE p.stage = 'AT_PICKUP_STATION' AND p.holder_kind = 'PICKUP_STATION'
              AND r.kind = 'STATION_PICKUP_READY' AND r.event_id > i.received_event_id
              AND r.pickup_code IS NOT NULL
            """;

    private static final String STATION_SCOPE = " AND pt.network_id = :network AND pt.site_unit_id = :station";

    private final JdbcClient jdbc;
    private final SecureRandom random = new SecureRandom();
    private final long ttlHours;

    StationPickupCodes(JdbcClient jdbc,
                       @Value("${delivery.pickup.code-ttl-hours:72}") long ttlHours) {
        this.jdbc = jdbc;
        if (ttlHours < 1) throw new IllegalArgumentException("取件码有效期必须为正数");
        this.ttlHours = ttlHours;
    }

    // Acquire before taking shared roster locks. Same station is the namespace for code-only scans.
    public void lockStation(long network, long station) {
        jdbc.sql("""
                SELECT id FROM org_unit WHERE id = :station AND parent_id = :network
                  AND kind = 'PICKUP_STATION' FOR UPDATE
                """).param("network", network).param("station", station).query(Long.class).optional()
                .orElseThrow(TransferRoster::notFound);
    }

    // The caller holds the station lock through insertion or backfill.
    public String availableCode(long network, long station) {
        int start = random.nextInt(CODE_SPACE);
        String candidate = String.format(Locale.ROOT, "%06d", start);
        if (!stationQuery("SELECT EXISTS (SELECT 1 ", network, station, " AND r.pickup_code = :code)")
                .param("code", candidate).query(Boolean.class).single()) {
            return candidate;
        }
        // A collision needs just one additional database read, even at high occupancy.
        var occupied = new HashSet<>(stationQuery("SELECT r.pickup_code ", network, station, "")
                .query(String.class).list());
        for (int offset = 0; offset < CODE_SPACE; offset++) {
            String code = String.format(Locale.ROOT, "%06d", (start + offset) % CODE_SPACE);
            if (!occupied.contains(code)) {
                return code;
            }
        }
        throw new ApiProblems.Failure(HttpStatus.CONFLICT, "PICKUP_CODE_UNAVAILABLE", "当前驿站取件码已用完。");
    }

    Optional<String> waybillForCode(long network, long station, String code) {
        // Keep ACTIVE_CODES unfiltered for collision checks; apply TTL only when resolving a credential for pickup.
        // LIMIT 2 leaves a corrupt or ambiguous credential unusable.
        var cutoff = BeijingTime.now().minusHours(ttlHours);
        var matches = stationQuery("SELECT DISTINCT p.waybill_no ", network, station,
                " AND r.pickup_code = :code AND r.completed_at > :cutoff LIMIT 2")
                .param("code", code).param("cutoff", cutoff).query(String.class).list();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    boolean isExpired(LocalDateTime completedAt) {
        return completedAt == null || !completedAt.isAfter(BeijingTime.now().minusHours(ttlHours));
    }

    private JdbcClient.StatementSpec stationQuery(String select, long network, long station, String suffix) {
        return jdbc.sql(select + ACTIVE_CODES + STATION_SCOPE + suffix)
                .param("network", network).param("station", station);
    }

    // Call after checking recipient ownership in the same read snapshot.
    public Optional<Credential> forAuthorizedParcel(long parcelId) {
        return jdbc.sql("""
                SELECT p.id, p.waybill_no, r.pickup_code, COALESCE(r.point_name_snapshot, pt.name) AS station_name,
                       COALESCE(r.destination_snapshot, pt.address) AS station_address, r.completed_at
                """ + ACTIVE_CODES + " AND p.id = :parcel AND r.completed_at > :cutoff ORDER BY r.id DESC LIMIT 1")
                .param("cutoff", BeijingTime.now().minusHours(ttlHours))
                .param("parcel", parcelId).query((row, index) -> {
                    OffsetDateTime readyAt = BeijingTime.fromDatabase(row.getObject("completed_at", LocalDateTime.class));
                    return new Credential(row.getString("id"),
                            row.getString("waybill_no"), row.getString("pickup_code"), row.getString("station_name"),
                            row.getString("station_address"), readyAt, readyAt.plusHours(ttlHours));
                }).optional();
    }

    public record Credential(String parcelId, String waybillNo, String pickupCode, String stationName,
                             String stationAddress, OffsetDateTime readyAt, OffsetDateTime expiresAt) {}
}

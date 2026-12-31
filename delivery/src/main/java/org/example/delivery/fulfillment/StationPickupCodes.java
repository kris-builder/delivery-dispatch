package org.example.delivery.fulfillment;

import java.security.SecureRandom;
import java.time.LocalDateTime;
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
    private static final String OCCUPIED = """
            FROM transfer_item i WHERE i.network_id=:network AND i.target_station_id=:station
              AND i.active_code IS NOT NULL
            """;
    private static final String VALID_CODE = """
            FROM transfer_item i JOIN parcel p ON p.id=i.active_parcel_id AND p.network_id=i.network_id
            JOIN delivery_action r ON r.id=i.ready_action_id AND r.parcel_id=i.parcel_id
                AND r.network_id=i.network_id AND r.actual_station_id=i.target_station_id
                AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKUP_READY'
            WHERE i.network_id=:network AND i.target_station_id=:station AND i.active_code=:code
              AND p.stage='AT_PICKUP_STATION' AND p.holder_kind='PICKUP_STATION'
              AND p.holder_station_id=i.target_station_id AND r.event_id>i.received_event_id
              AND (r.station_receipt_event_id=i.received_event_id
                   OR (r.legacy_source='DELIVERY_RESULT' AND r.station_receipt_event_id IS NULL))
            """;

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
        if (!stationQuery("SELECT EXISTS (SELECT 1 "+OCCUPIED+" AND i.active_code=:code)",network,station)
                .param("code", candidate).query(Boolean.class).single()) {
            return candidate;
        }
        // A collision needs just one additional database read, even at high occupancy.
        var occupied = new HashSet<>(stationQuery("SELECT i.active_code "+OCCUPIED,network,station)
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
        // Expired but uncollected codes remain reserved by active_code; expiry affects only authentication.
        var now = BeijingTime.now();
        var cutoff = now.minusHours(ttlHours);
        var matches = stationQuery("SELECT DISTINCT p.waybill_no "+VALID_CODE+"""
                AND ((i.code_expires_at IS NOT NULL AND i.code_expires_at>:now)
                  OR (i.code_expires_at IS NULL AND r.occurred_at>:cutoff)) LIMIT 2
                """,network,station).param("code",code).param("cutoff",cutoff).param("now",now)
                .query(String.class).list();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    LocalDateTime expiryAt(LocalDateTime issuedAt) {
        return issuedAt.plusHours(ttlHours);
    }

    boolean isExpired(LocalDateTime issuedAt, LocalDateTime expiresAt) {
        return issuedAt == null || !(expiresAt == null ? expiryAt(issuedAt) : expiresAt).isAfter(BeijingTime.now());
    }

    private JdbcClient.StatementSpec stationQuery(String select, long network, long station) {
        return jdbc.sql(select)
                .param("network", network).param("station", station);
    }

}

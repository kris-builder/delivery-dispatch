package org.example.delivery.tracking;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.example.delivery.eta.RouteEstimates;
import org.example.delivery.redis.ReadCache;
import tools.jackson.core.type.TypeReference;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class RecipientParcels {
    private static final Map<String, String> PUBLIC_LABELS = Map.of(
            "INBOUND_RECEIVED", "网点已入站",
            "COURIER_PICKED_UP", "配送员已领件",
            "COURIER_LOAD_RETURNED", "配送员已回库",
            "DELIVERED_TO_RECIPIENT", "已送达",
            "DELIVERY_FAILED", "未妥投/返站中",
            "STATION_RETURN_RECEIVED", "网点已收回",
            "STATION_PICKUP_READY", "驿站已备好待取",
            "STATION_PICKED_UP", "已领取");

    private static final String OWN_PHONE = """
            p.recipient_phone IN (:phone, :localPhone)
            AND CAST(p.recipient_phone AS BINARY) IN (:phone, :localPhone)
            """;
    private static final String HAS_FULFILLMENT = """
            NOT (p.stage = 'EXPECTED' AND EXISTS (
                SELECT 1 FROM inbound_receipt vr WHERE vr.parcel_id = p.id AND vr.voided_at IS NOT NULL
            ))
            AND EXISTS (SELECT 1 FROM parcel_event recorded
                    WHERE recorded.parcel_id = p.id
                      AND CAST(recorded.event_type AS BINARY) NOT IN ('INTERCEPT_REFUND', 'REROUTE_REQUEST'))
            """;
    private static final String OWN_WITH_FULFILLMENT = OWN_PHONE + " AND " + HAS_FULFILLMENT;

    private final JdbcClient jdbc;

    private final RouteEstimates estimates;

    private final ReadCache cache;

    RecipientParcels(JdbcClient jdbc, RouteEstimates estimates, ReadCache cache) {
        this.cache = cache;
        this.jdbc = jdbc;
        this.estimates = estimates;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(String phone, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查分页参数。");
        }
        long total = ownedQuery("SELECT COUNT(*) FROM parcel p WHERE " + OWN_WITH_FULFILLMENT, phone)
                .query(Long.class).single();
        var items = ownedQuery("""
                SELECT p.id, p.waybill_no, latest.event_type, latest.occurred_at,
                       r.point_name_snapshot, r.destination_snapshot
                FROM parcel p
                LEFT JOIN parcel_event latest ON latest.id = (
                    SELECT e.id FROM parcel_event e
                    WHERE e.parcel_id = p.id AND CAST(e.event_type AS BINARY) IN (:publicTypes)
                      AND NOT EXISTS (SELECT 1 FROM inbound_receipt vr WHERE vr.scan_event_id = e.id AND vr.voided_at IS NOT NULL)
                    ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1
                )
                LEFT JOIN delivery_result r ON r.event_id=latest.id
                    AND r.kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
                WHERE
                """ + OWN_WITH_FULFILLMENT + """
                ORDER BY latest.occurred_at DESC, p.id DESC
                LIMIT :limit OFFSET :offset
                """, phone).param("publicTypes", PUBLIC_LABELS.keySet())
                .param("limit", pageSize).param("offset", (long) (page - 1) * pageSize)
                .query((row, index) -> new Summary(row.getString("id"), row.getString("waybill_no"), publicEvent(row)))
                .list();
        return new Page(items, page, pageSize, total);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Detail> detail(String phone, long parcelId) {
        // Probe the recipient's phone/id index for both misses, before reading any event or agreement.
        var parcel = ownedQuery("""
                SELECT p.id, p.waybill_no, p.stage, p.preference_home_only, p.version
                FROM parcel p FORCE INDEX (ix_parcel_recipient_phone)
                WHERE p.id = :id AND
                """ + OWN_PHONE, phone).param("id", parcelId)
                .query((row, index) -> new Parcel(row.getString("id"), row.getString("waybill_no"), row.getString("stage"),
                        row.getBoolean("preference_home_only"), row.getLong("version"))).optional();
        if (parcel.isEmpty()) {
            return Optional.empty();
        }
        var owned = parcel.orElseThrow();
        var projection = cache.read(cache.scope("parcel:" + parcelId), Long.toString(owned.version()),
                new TypeReference<TrackingProjection>() {}, () -> loadProjection(parcelId),
                data -> data.timeline().isEmpty());
        return projection.map(data -> new Detail(owned.id(), owned.waybillNo(), data.method(), data.timeline(),
                estimates.recipientEstimate(parcelId, owned.stage()), estimates.actualDelivery(parcelId, owned.stage()),
                owned.homeOnly()));
    }

    private Optional<TrackingProjection> loadProjection(long parcelId) {
        var agreement = jdbc.sql("""
                SELECT a.method
                FROM parcel p
                LEFT JOIN delivery_agreement a ON a.active_parcel_id = p.id
                WHERE p.id = :id AND
                """ + HAS_FULFILLMENT).param("id", parcelId)
                .query((row, index) -> new Agreement(row.getString("method"))).optional();
        if (agreement.isEmpty()) {
            return Optional.empty();
        }
        var timeline = jdbc.sql("""
                SELECT e.event_type, e.occurred_at, r.point_name_snapshot, r.destination_snapshot
                FROM parcel_event e LEFT JOIN delivery_result r ON r.event_id=e.id
                    AND r.kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
                WHERE e.parcel_id = :id AND CAST(e.event_type AS BINARY) IN (:publicTypes)
                  AND NOT EXISTS (SELECT 1 FROM inbound_receipt vr WHERE vr.scan_event_id = e.id AND vr.voided_at IS NOT NULL)
                ORDER BY e.occurred_at, e.id
                """).param("id", parcelId).param("publicTypes", PUBLIC_LABELS.keySet())
                .query((row, index) -> publicEvent(row)).list();
        return Optional.of(new TrackingProjection(agreement.orElseThrow().method(), timeline));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean updatePreference(String phone, long parcelId, boolean homeOnly) {
        var owned = ownedQuery("""
                SELECT p.id FROM parcel p FORCE INDEX (ix_parcel_recipient_phone)
                WHERE p.id = :id AND
                """ + OWN_WITH_FULFILLMENT, phone).param("id", parcelId).query(Long.class).optional();
        if (owned.isEmpty()) {
            return false;
        }
        // Recheck under the primary row lock used by inbound writes and transfer publication.
        var locked = ownedQuery("""
                SELECT p.id FROM parcel p FORCE INDEX (PRIMARY) WHERE p.id = :id AND
                """ + OWN_WITH_FULFILLMENT + " FOR UPDATE", phone).param("id", parcelId)
                .query(Long.class).optional();
        if (locked.isEmpty()) {
            return false;
        }
        jdbc.sql("UPDATE parcel SET preference_home_only = :homeOnly WHERE id = :id")
                .param("id", parcelId).param("homeOnly", homeOnly).update();
        return true;
    }

    private JdbcClient.StatementSpec ownedQuery(String sql, String phone) {
        // Older manifests may store the same verified mainland number without the +86 prefix.
        return jdbc.sql(sql).param("phone", phone).param("localPhone", phone.substring(3));
    }

    private static Event publicEvent(ResultSet row) throws SQLException {
        String type = row.getString("event_type");
        if (type == null) {
            return null;
        }
        return new Event(type, PUBLIC_LABELS.get(type),
                BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                row.getString("point_name_snapshot"), row.getString("destination_snapshot"));
    }

    private record Parcel(String id, String waybillNo, String stage, boolean homeOnly, long version) {}
    private record TrackingProjection(String method, List<Event> timeline) {}
    private record Agreement(String method) {}
    record Summary(String parcelId, String waybillNo, Event latestEvent) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Event(String eventType, String label, OffsetDateTime occurredAt, String stationName, String stationAddress) {}
    record Page(List<Summary> items, int page, int pageSize, long total) {}
    record Detail(String parcelId, String waybillNo, String agreedMethod, List<Event> timeline,
                  RouteEstimates.EstimateView eta, RouteEstimates.ActualDelivery actualDelivery, boolean homeOnly) {}
}

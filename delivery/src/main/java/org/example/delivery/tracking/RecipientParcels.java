package org.example.delivery.tracking;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.example.delivery.eta.RouteEstimates;
import org.example.delivery.fulfillment.ParcelReadFields;
import org.example.delivery.fulfillment.StationPickupCodes;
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
    private final StationPickupCodes codes;
    private final Path proofRoot;

    RecipientParcels(JdbcClient jdbc, RouteEstimates estimates, ReadCache cache, StationPickupCodes codes,
                     @org.springframework.beans.factory.annotation.Value("${delivery.proof-root:}") String root) {
        this.proofRoot = root.isBlank() ? null : Path.of(root);
        this.cache = cache;
        this.jdbc = jdbc;
        this.estimates = estimates;
        this.codes = codes;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(String phone, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查分页参数。");
        }
        long total = ownedQuery("SELECT COUNT(*) FROM parcel p WHERE " + OWN_WITH_FULFILLMENT, phone)
                .query(Long.class).single();
        var items = ownedQuery("""
                SELECT p.id, p.waybill_no, e.event_type, e.occurred_at,
                       r.point_name_snapshot, r.destination_snapshot, e.details->>'$.signType' AS sign_type,
                """ + ParcelReadFields.ACTOR + """

                FROM parcel p
                LEFT JOIN parcel_event e ON e.id = (
                    SELECT e.id FROM parcel_event e
                    WHERE e.parcel_id = p.id AND CAST(e.event_type AS BINARY) IN (:publicTypes)
                      AND NOT EXISTS (SELECT 1 FROM inbound_receipt vr WHERE vr.scan_event_id = e.id AND vr.voided_at IS NOT NULL)
                    ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1
                )
                """ + ParcelReadFields.ACTOR_JOINS + """
                LEFT JOIN delivery_result r ON r.event_id=e.id
                    AND r.kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
                WHERE
                """ + OWN_WITH_FULFILLMENT + """
                ORDER BY e.occurred_at DESC, p.id DESC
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
                SELECT p.id, p.waybill_no, p.stage, p.preference_home_only, p.version,
                       p.recipient_name, p.recipient_phone, p.preference_time_window,
                       p.preference_leave_at_door, p.preference_contact_mode,
                """ + ParcelReadFields.ADDRESS + """
                FROM parcel p FORCE INDEX (ix_parcel_recipient_phone)
                WHERE p.id = :id AND
                """ + OWN_PHONE, phone).param("id", parcelId)
                .query((row, index) -> new Parcel(row.getString("id"), row.getString("waybill_no"), row.getString("stage"),
                        row.getBoolean("preference_home_only"), row.getLong("version"), row.getString("recipient_name"),
                        ParcelReadFields.maskedPhone(row.getString("recipient_phone")), row.getString("parcel_address"),
                        row.getString("preference_time_window"), row.getBoolean("preference_leave_at_door"),
                        row.getString("preference_contact_mode"))).optional();
        if (parcel.isEmpty()) {
            return Optional.empty();
        }
        var owned = parcel.orElseThrow();
        var projection = cache.read(cache.scope("parcel:" + parcelId), "tracking-v3:" + owned.version(),
                new TypeReference<TrackingProjection>() {}, () -> loadProjection(parcelId),
                data -> data.timeline().isEmpty());
        return projection.map(data -> new Detail(owned.id(), owned.waybillNo(), data.method(), data.timeline(),
                estimates.recipientEstimate(parcelId, owned.stage()), recipientDelivery(parcelId, owned.stage()),
                owned.homeOnly(), owned.recipientName(), owned.maskedPhone(), owned.address(),
                owned.timeWindow(), owned.leaveAtDoor(), owned.contactMode()));
    }

    private RouteEstimates.ActualDelivery recipientDelivery(long id, String stage) {
        var actual = estimates.actualDelivery(id, stage);
        if (actual == null || proofFile(id, actual.proofKey()).isEmpty()) return actual;
        return actual.withProofLink("/api/v1/me/parcels/" + id + "/proof");
    }

    // The read-only mount is managed by the operator. The courier can never select another parcel's folder.
    Optional<Path> proofFile(long id, String key) {
        if (proofRoot == null || key == null || !key.matches("[A-Za-z0-9._/-]+")) return Optional.empty();
        try {
            Path root = proofRoot.toRealPath();
            Path folder = root.resolve(Long.toString(id));
            Path file = folder.resolve(key).toRealPath();
            return file.startsWith(folder) && Files.isRegularFile(file) && Files.isReadable(file)
                    ? Optional.of(file) : Optional.empty();
        } catch (IOException unavailable) {
            return Optional.empty();
        }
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
                SELECT e.event_type, e.occurred_at, r.point_name_snapshot, r.destination_snapshot, e.details->>'$.signType' AS sign_type,
                """ + ParcelReadFields.ACTOR + """
                FROM parcel_event e LEFT JOIN delivery_result r ON r.event_id=e.id
                    AND r.kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
                """ + ParcelReadFields.ACTOR_JOINS + """
                WHERE e.parcel_id = :id AND CAST(e.event_type AS BINARY) IN (:publicTypes)
                  AND NOT EXISTS (SELECT 1 FROM inbound_receipt vr WHERE vr.scan_event_id = e.id AND vr.voided_at IS NOT NULL)
                ORDER BY e.occurred_at, e.id
                """).param("id", parcelId).param("publicTypes", PUBLIC_LABELS.keySet())
                .query((row, index) -> publicEvent(row)).list();
        return Optional.of(new TrackingProjection(agreement.orElseThrow().method(), timeline));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<StationPickupCodes.Credential> pickupCode(String phone, long parcelId) {
        var owned = ownedQuery("""
                SELECT p.id FROM parcel p FORCE INDEX (ix_parcel_recipient_phone)
                WHERE p.id = :id AND
                """ + OWN_PHONE, phone).param("id", parcelId).query(Long.class).optional();
        return owned.map(id -> codes.forAuthorizedParcel(id).orElseThrow(() -> new ApiProblems.Failure(
                HttpStatus.CONFLICT, "PICKUP_CODE_UNAVAILABLE", "当前运单没有可用的取件码。")));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<PreferenceView> updatePreference(String phone, long parcelId, PreferenceUpdate input) {
        var owned = ownedQuery("""
                SELECT p.id FROM parcel p FORCE INDEX (ix_parcel_recipient_phone)
                WHERE p.id = :id AND
                """ + OWN_WITH_FULFILLMENT, phone).param("id", parcelId).query(Long.class).optional();
        if (owned.isEmpty()) {
            return Optional.empty();
        }
        // Recheck under the primary row lock used by inbound writes and transfer publication.
        var locked = ownedQuery("""
                SELECT p.id FROM parcel p FORCE INDEX (PRIMARY) WHERE p.id = :id AND
                """ + OWN_WITH_FULFILLMENT + " FOR UPDATE", phone).param("id", parcelId)
                .query(Long.class).optional();
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        jdbc.sql("""
                UPDATE parcel SET preference_home_only = :homeOnly,
                    preference_time_window = IF(:setTimeWindow, :timeWindow, preference_time_window),
                    preference_leave_at_door = COALESCE(:leaveAtDoor, preference_leave_at_door),
                    preference_contact_mode = IF(:setContact, :contact, preference_contact_mode)
                WHERE id = :id
                """).param("id", parcelId).param("homeOnly", input.homeOnly())
                .param("setTimeWindow", input.setTimeWindow()).param("timeWindow", input.timeWindow())
                .param("leaveAtDoor", input.leaveAtDoor())
                .param("setContact", input.setContactPreference()).param("contact", input.contactPreference()).update();
        return jdbc.sql("""
                SELECT id, preference_home_only, preference_time_window, preference_leave_at_door, preference_contact_mode
                FROM parcel WHERE id = :id
                """).param("id", parcelId).query((row, index) -> new PreferenceView(row.getString("id"),
                        row.getBoolean("preference_home_only"), row.getString("preference_time_window"),
                        row.getBoolean("preference_leave_at_door"), row.getString("preference_contact_mode"))).optional();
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
        String label = PUBLIC_LABELS.get(type);
        if ("DELIVERED_TO_RECIPIENT".equals(type)) {
            label = switch (String.valueOf(row.getString("sign_type"))) {
                case "SELF" -> "本人签收";
                case "FAMILY" -> "家人代收";
                case "GUARD" -> "门卫或物业代收";
                default -> label;
            };
        }
        return new Event(type, label,
                BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                row.getString("point_name_snapshot"), row.getString("destination_snapshot"),
                row.getString("actor_name"), row.getString("role_code"));
    }

    private record Parcel(String id, String waybillNo, String stage, boolean homeOnly, long version,
                          String recipientName, String maskedPhone, String address, String timeWindow,
                          boolean leaveAtDoor, String contactMode) {}
    private record TrackingProjection(String method, List<Event> timeline) {}
    private record Agreement(String method) {}
    record Summary(String parcelId, String waybillNo, Event latestEvent) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Event(String eventType, String label, OffsetDateTime occurredAt, String stationName, String stationAddress,
                 @JsonInclude(JsonInclude.Include.ALWAYS) String actorName,
                 @JsonInclude(JsonInclude.Include.ALWAYS) String actorRole) {}
    record Page(List<Summary> items, int page, int pageSize, long total) {}
    record Detail(String parcelId, String waybillNo, String agreedMethod, List<Event> timeline,
                  RouteEstimates.EstimateView eta, RouteEstimates.ActualDelivery actualDelivery, boolean homeOnly,
                  String recipientName, String maskedPhone, String address, String preferenceTimeWindow,
                  boolean preferenceLeaveAtDoor, String preferenceContactMode) {}
    record PreferenceUpdate(boolean homeOnly, boolean setTimeWindow, String timeWindow, Boolean leaveAtDoor,
                            boolean setContactPreference, String contactPreference) {}
    record PreferenceView(String parcelId, boolean homeOnly, String timeWindow, boolean leaveAtDoor,
                          String contactPreference) {}
}

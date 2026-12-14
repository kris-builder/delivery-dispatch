package org.example.delivery.fulfillment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.example.delivery.eta.RouteEstimates;
import org.example.delivery.fulfillment.InboundAreaMatcher.PendingReason;
import org.example.delivery.fulfillment.InboundReceipts.ReceiptArea;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class WaybillLookup {
    private static final String PARCELS = """
            FROM parcel p
            LEFT JOIN inbound_receipt r ON r.active_parcel_id = p.id
            LEFT JOIN inbound_batch b ON b.id = r.batch_id AND b.network_id = p.network_id
            WHERE p.network_id = :unit
            """;
    private static final String SELECT = """
            SELECT p.id, p.waybill_no, p.address_area_id, p.address_area_name, p.pending_area_reason, p.stage,
                   r.received_at, b.id AS batch_id, b.source_batch_no, p.recipient_name, p.recipient_phone,
            """ + ParcelReadFields.ADDRESS;
    private static final String EVENT_SCOPE = """
            (e.actor_unit_id = p.network_id OR EXISTS (
                SELECT 1 FROM org_unit station
                WHERE station.id = e.actor_unit_id AND station.parent_id = p.network_id
                  AND station.kind = 'PICKUP_STATION'
            )) AND e.event_type NOT IN ('INTERCEPT_REFUND', 'REROUTE_REQUEST')
            """;
    private static final Map<String, String> STATUS_FILTERS = Map.ofEntries(
            Map.entry("EXPECTED", "r.received_at IS NULL AND p.stage NOT IN ('QUARANTINED','RETURNED_UPSTREAM','DAMAGED_CLOSED')"),
            Map.entry("PENDING_AREA", "r.received_at IS NOT NULL AND p.address_area_id IS NULL AND p.stage NOT IN ('QUARANTINED','RETURNED_UPSTREAM','DAMAGED_CLOSED')"),
            Map.entry("RECEIVED", "r.received_at IS NOT NULL AND p.address_area_id IS NOT NULL AND p.stage NOT IN ('QUARANTINED','RETURNED_UPSTREAM','DAMAGED_CLOSED')"),
            Map.entry("QUARANTINED", "p.stage = 'QUARANTINED'"),
            Map.entry("RETURNED_UPSTREAM", "p.stage = 'RETURNED_UPSTREAM'"),
            Map.entry("DAMAGED_CLOSED", "p.stage = 'DAMAGED_CLOSED'"),
            Map.entry("IN_STATION", "p.stage IN ('IN_STATION','STATION_RETURNED')"),
            Map.entry("OUT_FOR_DELIVERY", "p.stage = 'OUT_FOR_DELIVERY'"),
            Map.entry("AT_PICKUP_STATION", "p.stage = 'AT_PICKUP_STATION'"),
            Map.entry("AWAITING_PICKUP", """
                    p.stage = 'AT_PICKUP_STATION' AND EXISTS (
                        SELECT 1 FROM delivery_result d
                        JOIN parcel_authorization a ON a.parcel_id = p.id AND a.kind = 'STATION_TRANSFER' AND a.status = 'USED'
                        JOIN transfer_item i ON i.id = a.transfer_item_id
                        WHERE d.parcel_id = p.id AND d.actual_point_id = p.holder_point_id
                          AND d.kind = 'STATION_PICKUP_READY' AND d.event_id > i.received_event_id
                    )
                    """),
            Map.entry("DELIVERED", "p.stage = 'DELIVERED'"),
            Map.entry("PENDING_STATION_RETURN", "p.stage = 'PENDING_STATION_RETURN'"),
            Map.entry("EXCEPTION", "p.stage IN ('QUARANTINED','RETURNED_UPSTREAM','DAMAGED_CLOSED')"));

    private final JdbcClient jdbc;
    private final RouteEstimates estimates;

    WaybillLookup(JdbcClient jdbc, RouteEstimates estimates) {
        this.jdbc = jdbc;
        this.estimates = estimates;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result find(EmployeePrincipal employee, String waybill) {
        InboundBatches.requireNetworkStaff(employee, false);
        var parcel = jdbc.sql(SELECT + PARCELS + " AND p.waybill_no = :waybill")
                .param("unit", employee.unitId()).param("waybill", waybill)
                .query(WaybillLookup::parcel).optional().orElseThrow(() -> new ApiProblems.Failure(
                        HttpStatus.NOT_FOUND, "WAYBILL_NOT_FOUND", "本网点查不到该运单，请核对完整单号。"));
        return results(employee.unitId(), List.of(parcel)).getFirst();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page search(EmployeePrincipal employee, String waybill, String status, String area, String q,
                       int page, int pageSize) {
        InboundBatches.requireNetworkStaff(employee, false);
        var params = new HashMap<String, Object>();
        params.put("unit", employee.unitId());
        var filter = new StringBuilder();
        if (page < 1 || pageSize < 1 || pageSize > 100 || status != null && !STATUS_FILTERS.containsKey(status)) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查运单筛选和分页参数。");
        }
        if (waybill != null) {
            filter.append(" AND p.waybill_no = :waybill");
            params.put("waybill", waybill);
        }
        if (status != null) {
            filter.append(" AND ").append(STATUS_FILTERS.get(status));
        }
        if (area != null) {
            filter.append(" AND (CAST(p.address_area_id AS CHAR) = :area OR p.address_area_name = :area)");
            params.put("area", area);
        }
        if (q != null) {
            filter.append("""
                     AND (LOCATE(:q, p.waybill_no) > 0 OR LOCATE(:q, p.recipient_name) > 0
                          OR (CHAR_LENGTH(:q) BETWEEN 1 AND 4 AND RIGHT(p.recipient_phone, CHAR_LENGTH(:q)) = :q)
                          OR LOCATE(:q, p.address) > 0 OR LOCATE(:q, p.street) > 0 OR LOCATE(:q, p.community) > 0)
                    """);
            params.put("q", q);
        }
        String from = PARCELS + filter;
        long total = jdbc.sql("SELECT COUNT(*) " + from).params(params).query(Long.class).single();
        var parcels = jdbc.sql(SELECT + from + "\n" + """
                ORDER BY GREATEST(p.updated_at, COALESCE((
                    SELECT MAX(e.occurred_at) FROM parcel_event e WHERE e.parcel_id = p.id AND
                """ + EVENT_SCOPE + """
                ), p.updated_at)) DESC, p.id DESC
                LIMIT :limit OFFSET :offset
                """).params(params).param("limit", pageSize).param("offset", (long) (page - 1) * pageSize)
                .query(WaybillLookup::parcel).list();
        return new Page(results(employee.unitId(), parcels), page, pageSize, total);
    }

    private List<Result> results(long unit, List<Parcel> parcels) {
        if (parcels.isEmpty()) {
            return List.of();
        }
        var ids = parcels.stream().map(Parcel::id).toList();
        var expected = new HashMap<Long, List<Batch>>();
        jdbc.sql("""
                SELECT e.parcel_id, b.id, b.source_batch_no FROM inbound_expected e
                JOIN inbound_batch b ON b.id = e.batch_id
                WHERE e.parcel_id IN (:ids) AND b.network_id = :unit ORDER BY b.id
                """).param("ids", ids).param("unit", unit).query(row -> {
                    expected.computeIfAbsent(row.getLong("parcel_id"), ignored -> new ArrayList<>())
                            .add(new Batch(row.getString("id"), row.getString("source_batch_no")));
                });
        var events = new HashMap<Long, List<Event>>();
        jdbc.sql("SELECT e.parcel_id, e.event_type, e.occurred_at, " + ParcelReadFields.ACTOR + """
                FROM parcel_event e JOIN parcel p ON p.id = e.parcel_id
                """ + ParcelReadFields.ACTOR_JOINS + """
                WHERE e.parcel_id IN (:ids) AND
                """ + EVENT_SCOPE + " ORDER BY e.occurred_at, e.id")
                .param("ids", ids).query(row -> {
                    events.computeIfAbsent(row.getLong("parcel_id"), ignored -> new ArrayList<>())
                            .add(new Event(row.getString("event_type"),
                                    BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                                    row.getString("actor_name"), row.getString("role_code")));
                });
        var eta = estimates.batchEstimates(parcels.stream().filter(p -> "OUT_FOR_DELIVERY".equals(p.stage()))
                .map(Parcel::id).toList());
        return parcels.stream().map(p -> new Result(Long.toString(p.id()), p.waybillNo(), p.status(),
                p.firstReceivedAt(), p.receivedBatch(), p.area(), p.pendingAreaReason(),
                expected.getOrDefault(p.id(), List.of()), events.getOrDefault(p.id(), List.of()),
                p.recipientName(), p.maskedPhone(), p.address(), eta.get(p.id()))).toList();
    }

    private static Parcel parcel(ResultSet row, int index) throws SQLException {
        var received = row.getObject("received_at", LocalDateTime.class);
        String batch = row.getString("batch_id");
        String area = row.getString("address_area_id");
        String reason = row.getString("pending_area_reason");
        return new Parcel(row.getLong("id"), row.getString("waybill_no"), row.getString("stage"),
                received == null ? null : BeijingTime.fromDatabase(received),
                batch == null ? null : new Batch(batch, row.getString("source_batch_no")),
                received == null || area == null ? null : new ReceiptArea(area, row.getString("address_area_name")),
                received == null || reason == null ? null : PendingReason.valueOf(reason),
                row.getString("recipient_name"), ParcelReadFields.maskedPhone(row.getString("recipient_phone")),
                row.getString("parcel_address"));
    }

    enum Status { EXPECTED, PENDING_AREA, RECEIVED, QUARANTINED, RETURNED_UPSTREAM, DAMAGED_CLOSED }
    private record Parcel(long id, String waybillNo, String stage, OffsetDateTime firstReceivedAt, Batch receivedBatch,
                          ReceiptArea area, PendingReason pendingAreaReason, String recipientName, String maskedPhone,
                          String address) {
        Status status() {
            return switch (stage) {
                case "QUARANTINED" -> Status.QUARANTINED;
                case "RETURNED_UPSTREAM" -> Status.RETURNED_UPSTREAM;
                case "DAMAGED_CLOSED" -> Status.DAMAGED_CLOSED;
                default -> firstReceivedAt == null ? Status.EXPECTED : area == null ? Status.PENDING_AREA : Status.RECEIVED;
            };
        }
    }
    record Batch(String id, String sourceBatchNo) {}
    record Event(String type, OffsetDateTime occurredAt, String actorName, String actorRole) {}
    record Result(String parcelId, String waybillNo, Status status, OffsetDateTime firstReceivedAt, Batch receivedBatch,
                  ReceiptArea area, PendingReason pendingAreaReason, List<Batch> expectedBatches, List<Event> events,
                  String recipientName, String maskedPhone, String address, RouteEstimates.EstimateView estimate) {}
    record Page(List<Result> items, int page, int pageSize, long total) {}
}

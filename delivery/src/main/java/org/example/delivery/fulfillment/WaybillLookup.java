package org.example.delivery.fulfillment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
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
    private static final String HOLDER_JOINS = """
            LEFT JOIN org_unit hu ON hu.id = p.holder_unit_id AND hu.id = p.network_id
            LEFT JOIN worker_profile hw ON hw.id = p.holder_worker_id AND hw.unit_id = p.network_id
            LEFT JOIN pickup_point hp ON hp.id = p.holder_point_id AND hp.network_id = p.network_id
            """;
    private static final String PARCELS = """
            FROM parcel p
            LEFT JOIN inbound_receipt r ON r.active_parcel_id = p.id
            LEFT JOIN inbound_batch b ON b.id = r.batch_id AND b.network_id = p.network_id
            LEFT JOIN parcel_authorization pa ON pa.parcel_id = p.id AND pa.kind = 'HOME_PICKUP' AND pa.status <> 'REVOKED'
            LEFT JOIN worker_profile aw ON aw.id = pa.authorized_worker_id AND aw.unit_id = p.network_id
            """ + HOLDER_JOINS + " WHERE p.network_id = :unit ";
    private static final String READY = """
            p.stage = 'AT_PICKUP_STATION' AND EXISTS (
                SELECT 1 FROM delivery_result d
                JOIN parcel_authorization a ON a.parcel_id = p.id AND a.kind = 'STATION_TRANSFER' AND a.status = 'USED'
                JOIN transfer_item i ON i.id = a.transfer_item_id
                WHERE d.parcel_id = p.id AND d.actual_point_id = p.holder_point_id
                  AND d.kind = 'STATION_PICKUP_READY' AND d.event_id > i.received_event_id
            )
            """;
    private static final String DISPLAY_STATE = """
            CASE
                WHEN p.stage = 'AT_PICKUP_STATION' THEN CASE
                    WHEN p.holder_kind IS NULL OR p.holder_kind <> 'PICKUP_STATION' OR hp.id IS NULL THEN 'UNKNOWN'
                    WHEN %s THEN 'AWAITING_PICKUP'
                    ELSE 'AT_PICKUP_STATION' END
                WHEN p.stage = 'PENDING_STATION_RETURN' THEN CASE
                    WHEN p.holder_kind = 'WORKER' AND hw.kind = 'NETWORK_COURIER' THEN p.stage
                    ELSE 'UNKNOWN' END
                WHEN p.stage IN ('EXPECTED', 'IN_STATION', 'STATION_RETURNED', 'OUT_FOR_DELIVERY',
                                 'IN_TRANSFER', 'QUARANTINED', 'DELIVERED', 'RETURNED_UPSTREAM', 'DAMAGED_CLOSED') THEN p.stage
                ELSE 'UNKNOWN'
            END
            """.formatted(READY);
    private static final String HOLDER = """
            p.holder_kind, CASE p.holder_kind
                WHEN 'NETWORK' THEN hu.name
                WHEN 'WORKER' THEN hw.display_name
                WHEN 'PICKUP_STATION' THEN hp.name
            END AS holder_name
            """;
    private static final String SELECT = """
            SELECT p.id, p.waybill_no, p.version AS parcel_version, p.address_area_id, p.address_area_name,
                   p.pending_area_reason, p.stage, r.received_at, b.id AS batch_id, b.source_batch_no,
                   p.recipient_name, p.recipient_phone,
                   pa.authorized_worker_id AS assignee_worker_id, aw.display_name AS assignee_worker_name,
                   pa.status AS assignee_auth_status, pa.version AS assignee_auth_version,
                   pa.earliest_pickup_date,
            """ + DISPLAY_STATE + " AS display_state, " + HOLDER + ", " + ParcelReadFields.ADDRESS;
    private static final String EVENT_SCOPE = """
            (e.actor_unit_id = p.network_id OR EXISTS (
                SELECT 1 FROM org_unit station
                WHERE station.id = e.actor_unit_id AND station.parent_id = p.network_id
                  AND station.kind = 'PICKUP_STATION'
            )) AND e.event_type NOT IN ('INTERCEPT_REFUND', 'REROUTE_REQUEST')
            """;
    private static final String LATEST_EVENT = """
            SELECT e.event_type, e.occurred_at FROM parcel_event e FORCE INDEX (ix_parcel_event_timeline)
            WHERE e.parcel_id = p.id AND
            """ + EVENT_SCOPE + " ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1";
    private static final String RECEIVED_DURING_DAY =
            "b.id IS NOT NULL AND r.received_at >= :start AND r.received_at < :end";
    private static final String DELIVERED_DURING_DAY = """
            EXISTS (
                SELECT 1 FROM delivery_result d JOIN parcel_event e ON e.id = d.event_id AND e.parcel_id = p.id
                WHERE d.parcel_id = p.id AND d.kind IN ('DELIVERED_TO_RECIPIENT', 'STATION_PICKED_UP')
                  AND e.event_type = d.kind AND d.completed_at >= :start AND d.completed_at < :end
                  AND NOT EXISTS (SELECT 1 FROM delivery_result newer WHERE newer.supersedes_result_id = d.id)
                  AND %s
            )
            """.formatted(EVENT_SCOPE);
    private static final String OVERVIEW_COUNTS = """
            SELECT %s AS display_state, COUNT(*) AS quantity,
                   SUM(CASE WHEN %s THEN 1 ELSE 0 END) AS received_today,
                   SUM(CASE WHEN %s THEN 1 ELSE 0 END) AS delivered_today
            %s GROUP BY display_state
            """.formatted(DISPLAY_STATE, RECEIVED_DURING_DAY, DELIVERED_DURING_DAY, PARCELS);
    private static final String OVERVIEW_QUEUE = """
            SELECT p.waybill_no, %s AS display_state, %s,
                   last_event.event_type, last_event.occurred_at
            FROM parcel p %s
            LEFT JOIN LATERAL (%s) last_event ON TRUE
            WHERE p.network_id = :unit AND %s IN (:states)
            ORDER BY last_event.occurred_at IS NULL, last_event.occurred_at, p.id
            LIMIT 8
            """.formatted(DISPLAY_STATE, HOLDER, HOLDER_JOINS, LATEST_EVENT, DISPLAY_STATE);
    private static final List<DisplayState> CURRENT = List.of(DisplayState.IN_STATION, DisplayState.OUT_FOR_DELIVERY,
            DisplayState.PENDING_STATION_RETURN, DisplayState.STATION_RETURNED, DisplayState.IN_TRANSFER,
            DisplayState.AT_PICKUP_STATION, DisplayState.AWAITING_PICKUP, DisplayState.QUARANTINED);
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
            Map.entry("AWAITING_PICKUP", READY),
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
    public Page search(EmployeePrincipal employee, String waybill, String status, String area, String q, Filter facts,
                       int page, int pageSize) {
        return search(employee, waybill, status, area, q, facts, null, false, page, pageSize);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page search(EmployeePrincipal employee, String waybill, String status, String area, String q, Filter facts,
                       Long assigneeWorkerId, boolean onLeaveUncollected, int page, int pageSize) {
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
        if (facts.displayState() != null) {
            filter.append(" AND ").append(DISPLAY_STATE).append(" = :displayState");
            params.put("displayState", facts.displayState().name());
        }
        if (facts.activity() != null) {
            filter.append(" AND ").append(facts.activity().predicate);
            addDay(params, facts.businessDate());
        }
        if (area != null) {
            filter.append(" AND (CAST(p.address_area_id AS CHAR) = :area OR p.address_area_name = :area)");
            params.put("area", area);
        }
        if (assigneeWorkerId != null) {
            filter.append(" AND pa.authorized_worker_id = :assigneeWorkerId");
            params.put("assigneeWorkerId", assigneeWorkerId);
        }
        if (onLeaveUncollected) {
            filter.append("""
                     AND pa.status = 'ACTIVE' AND p.stage = 'IN_STATION' AND p.holder_kind = 'NETWORK'
                     AND EXISTS (
                         SELECT 1 FROM shift_member sm JOIN duty_shift ds ON ds.id = sm.shift_id
                         WHERE ds.unit_id = p.network_id AND ds.service_date = :leaveDay
                           AND sm.worker_id = pa.authorized_worker_id AND sm.duty_status = 'ON_LEAVE'
                     )
                    """);
            params.put("leaveDay", BeijingTime.today());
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview(EmployeePrincipal employee) {
        InboundBatches.requireNetworkStaff(employee, false);
        var asOf = BeijingTime.now();
        var date = asOf.toLocalDate();
        var params = new HashMap<String, Object>();
        params.put("unit", employee.unitId());
        addDay(params, date);
        var counts = new EnumMap<DisplayState, Long>(DisplayState.class);
        var groups = jdbc.sql(OVERVIEW_COUNTS)
                .params(params).query((row, index) -> new CountGroup(
                        DisplayState.valueOf(row.getString("display_state")), row.getLong("quantity"),
                        row.getLong("received_today"), row.getLong("delivered_today"))).list();
        groups.forEach(group -> counts.put(group.state(), group.quantity()));
        var current = CURRENT.stream().map(state -> new Metric(counts.getOrDefault(state, 0L),
                new Filter(state, null, null))).toList();
        var today = List.of(
                new Metric(groups.stream().mapToLong(CountGroup::received).sum(), new Filter(null, Activity.RECEIVED, date)),
                new Metric(groups.stream().mapToLong(CountGroup::delivered).sum(), new Filter(null, Activity.DELIVERED, date)));

        var queue = jdbc.sql(OVERVIEW_QUEUE)
                .param("unit", employee.unitId())
                .param("states", List.of(DisplayState.PENDING_STATION_RETURN.name(), DisplayState.QUARANTINED.name()))
                .query((row, index) -> new WorkItem(row.getString("waybill_no"),
                        DisplayState.valueOf(row.getString("display_state")), holder(row), row.getString("event_type"),
                        timestamp(row, "occurred_at"))).list();
        long onLeaveUncollected = jdbc.sql("""
                SELECT COUNT(*)
                FROM parcel_authorization pa
                JOIN parcel p ON p.id = pa.parcel_id AND p.network_id = pa.unit_id
                WHERE pa.unit_id = :unit AND pa.kind = 'HOME_PICKUP' AND pa.status = 'ACTIVE'
                  AND p.stage = 'IN_STATION' AND p.holder_kind = 'NETWORK' AND p.holder_unit_id = :unit
                  AND EXISTS (
                      SELECT 1 FROM shift_member sm JOIN duty_shift ds ON ds.id = sm.shift_id
                      WHERE ds.unit_id = :unit AND ds.service_date = :day
                        AND sm.worker_id = pa.authorized_worker_id AND sm.duty_status = 'ON_LEAVE'
                  )
                """).param("unit", employee.unitId()).param("day", date).query(Long.class).single();
        return new Overview(BeijingTime.fromDatabase(asOf), date, current, today, queue, onLeaveUncollected);
    }

    private static void addDay(Map<String, Object> params, LocalDate date) {
        params.put("start", date.atStartOfDay());
        params.put("end", date.plusDays(1).atStartOfDay());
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
                p.recipientName(), p.maskedPhone(), p.address(), eta.get(p.id()), p.displayState(), p.holder(),
                Long.toString(p.parcelVersion()), p.assignee())).toList();
    }

    private static Parcel parcel(ResultSet row, int index) throws SQLException {
        var received = row.getObject("received_at", LocalDateTime.class);
        String batch = row.getString("batch_id");
        String area = row.getString("address_area_id");
        String reason = row.getString("pending_area_reason");
        String assigneeId = row.getString("assignee_worker_id");
        LocalDate earliest = row.getObject("earliest_pickup_date", LocalDate.class);
        Assignee assignee = assigneeId == null ? null : new Assignee(
                assigneeId, row.getString("assignee_worker_name"),
                row.getString("assignee_auth_status"), row.getString("assignee_auth_version"),
                earliest == null ? null : earliest.toString());
        return new Parcel(row.getLong("id"), row.getString("waybill_no"), row.getLong("parcel_version"),
                row.getString("stage"),
                received == null ? null : BeijingTime.fromDatabase(received),
                batch == null ? null : new Batch(batch, row.getString("source_batch_no")),
                received == null || area == null ? null : new ReceiptArea(area, row.getString("address_area_name")),
                received == null || reason == null ? null : PendingReason.valueOf(reason),
                row.getString("recipient_name"), ParcelReadFields.maskedPhone(row.getString("recipient_phone")),
                row.getString("parcel_address"), DisplayState.valueOf(row.getString("display_state")), holder(row),
                assignee);
    }

    private static Holder holder(ResultSet row) throws SQLException {
        String kind = row.getString("holder_kind");
        return kind == null ? null : new Holder(kind, row.getString("holder_name"));
    }

    private static OffsetDateTime timestamp(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, LocalDateTime.class);
        return value == null ? null : BeijingTime.fromDatabase(value);
    }

    enum DisplayState {
        EXPECTED, IN_STATION, OUT_FOR_DELIVERY, PENDING_STATION_RETURN, STATION_RETURNED, IN_TRANSFER,
        AT_PICKUP_STATION, AWAITING_PICKUP, QUARANTINED, DELIVERED, RETURNED_UPSTREAM, DAMAGED_CLOSED, UNKNOWN
    }
    enum Activity {
        RECEIVED(RECEIVED_DURING_DAY), DELIVERED(DELIVERED_DURING_DAY);

        private final String predicate;

        Activity(String predicate) {
            this.predicate = predicate;
        }
    }
    record Filter(DisplayState displayState, Activity activity, LocalDate businessDate) {}
    private record CountGroup(DisplayState state, long quantity, long received, long delivered) {}
    record Metric(long count, Filter filter) {}
    record Overview(OffsetDateTime asOf, LocalDate businessDate, List<Metric> current, List<Metric> today,
                    List<WorkItem> workQueue, long onLeaveUncollectedCount) {}
    record WorkItem(String waybillNo, DisplayState displayState, Holder holder, String lastEventType,
                    OffsetDateTime lastEventAt) {}
    record Holder(String kind, String name) {}
    record Assignee(String workerId, String workerName, String authorizationStatus, String authorizationVersion,
                    String earliestPickupDate) {}
    enum Status { EXPECTED, PENDING_AREA, RECEIVED, QUARANTINED, RETURNED_UPSTREAM, DAMAGED_CLOSED }
    private record Parcel(long id, String waybillNo, long parcelVersion, String stage, OffsetDateTime firstReceivedAt,
                          Batch receivedBatch, ReceiptArea area, PendingReason pendingAreaReason, String recipientName,
                          String maskedPhone, String address, DisplayState displayState, Holder holder,
                          Assignee assignee) {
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
                  String recipientName, String maskedPhone, String address, RouteEstimates.EstimateView estimate,
                  DisplayState displayState, Holder holder, String parcelVersion, Assignee assignee) {}
    record Page(List<Result> items, int page, int pageSize, long total) {}
}

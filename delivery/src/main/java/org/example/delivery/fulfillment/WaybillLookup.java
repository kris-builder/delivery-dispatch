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
            LEFT JOIN employee hw ON hw.id = p.holder_employee_id AND hw.unit_id = p.network_id
            LEFT JOIN org_unit hp ON hp.id = p.holder_station_id AND hp.parent_id = p.network_id AND hp.kind='PICKUP_STATION'
            """;
    private static final String PARCELS = """
            FROM parcel p
            LEFT JOIN inbound_receipt r ON r.active_parcel_id = p.id
            LEFT JOIN inbound_batch b ON b.id = r.batch_id AND b.network_id = p.network_id
            LEFT JOIN employee aw ON aw.id = p.assigned_employee_id AND aw.unit_id = p.network_id
            """ + HOLDER_JOINS + " WHERE p.network_id = :unit ";
    private static final String READY = """
            p.stage = 'AT_PICKUP_STATION' AND EXISTS (
                SELECT 1 FROM transfer_item i JOIN delivery_action d ON d.id=i.ready_action_id
                WHERE i.active_parcel_id=p.id AND i.authorization_status='USED' AND i.network_id=p.network_id
                  AND i.target_station_id=p.holder_station_id AND d.parcel_id=p.id
                  AND d.network_id=p.network_id AND d.actual_station_id=p.holder_station_id
                  AND d.row_kind='RESULT' AND d.action_kind = 'STATION_PICKUP_READY' AND d.event_id > i.received_event_id
                    AND (d.station_receipt_event_id=i.received_event_id OR
                         (d.legacy_source='DELIVERY_RESULT' AND d.station_receipt_event_id IS NULL))
            )
            """;
    private static final String DISPLAY_STATE = """
            CASE
                WHEN p.stage = 'AT_PICKUP_STATION' THEN CASE
                    WHEN p.holder_kind IS NULL OR p.holder_kind <> 'PICKUP_STATION' OR hp.id IS NULL THEN 'UNKNOWN'
                    WHEN %s THEN 'AWAITING_PICKUP'
                    ELSE 'AT_PICKUP_STATION' END
                WHEN p.stage = 'PENDING_STATION_RETURN' THEN CASE
                    WHEN p.holder_kind = 'WORKER' AND hw.legacy_worker_kind = 'NETWORK_COURIER' THEN p.stage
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
                WHEN 'PICKUP_STATION' THEN hp.station_pickup_name
            END AS holder_name
            """;
    private static final String SELECT = """
            SELECT p.id, p.waybill_no, p.version AS parcel_version, p.address_area_id, p.address_area_name,
                   p.pending_area_reason, p.stage, r.received_at, b.id AS batch_id, b.source_batch_no,
                   p.recipient_name, p.recipient_phone,
                   aw.legacy_worker_id AS assignee_worker_id, aw.display_name AS assignee_worker_name,
                   EXISTS (
                       SELECT 1 FROM courier_leave l
                       WHERE l.employee_id = p.assigned_employee_id AND l.status = 'ACTIVE'
                         AND l.start_date <= :businessDay AND l.end_date >= :businessDay
                   ) AS assignee_on_leave,
            """ + DISPLAY_STATE + " AS display_state, " + HOLDER + ", " + ParcelReadFields.ADDRESS;
    private static final String EVENT_SCOPE = """
            (e.actor_unit_id = p.network_id OR EXISTS (
                SELECT 1 FROM org_unit station
                WHERE station.id = e.actor_unit_id AND station.parent_id = p.network_id
                  AND station.kind = 'PICKUP_STATION'
            )) AND e.event_type NOT IN ('INTERCEPT_REFUND', 'REROUTE_REQUEST',
                'TASK_SNAPSHOT_MIGRATED','TASK_RECORDED','TASK_SNAPSHOT_SYNTHETIC','AUTHORIZATION_SNAPSHOT_MIGRATED')
            """;
    private static final String LATEST_EVENT = """
            SELECT e.event_type, e.occurred_at FROM parcel_event e FORCE INDEX (ix_parcel_event_timeline)
            WHERE e.parcel_id = p.id AND
            """ + EVENT_SCOPE + " ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1";
    private static final String RECEIVED_DURING_DAY =
            "b.id IS NOT NULL AND r.received_at >= :start AND r.received_at < :end";
    private static final String DELIVERED_DURING_DAY = """
            EXISTS (
                SELECT 1 FROM delivery_action d JOIN parcel_event e ON e.id = d.event_id AND e.parcel_id = p.id
                WHERE d.parcel_id = p.id AND d.row_kind='RESULT' AND d.action_kind IN ('DELIVERED_TO_RECIPIENT', 'STATION_PICKED_UP')
                  AND e.event_type = d.action_kind AND d.occurred_at >= :start AND d.occurred_at < :end
                  AND NOT EXISTS (SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id = d.id)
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
                   CASE WHEN p.stage='QUARANTINED' THEN 'QUARANTINE' ELSE 'DELIVERY_PROBLEM' END AS queue_kind,
                   last_event.event_type, last_event.occurred_at
            FROM parcel p %s
            LEFT JOIN LATERAL (%s) last_event ON TRUE
            WHERE p.network_id = :unit AND (
                p.stage='QUARANTINED' OR (
                    ((p.stage='OUT_FOR_DELIVERY' AND p.holder_kind='WORKER' AND hw.legacy_worker_kind='NETWORK_COURIER')
                     OR (p.stage='IN_STATION' AND p.holder_kind='NETWORK' AND p.holder_unit_id=p.network_id))
                    AND EXISTS (
                        SELECT 1 FROM issue_case x
                        WHERE x.category<>'INBOUND' AND x.reported_parcel_id=p.id AND x.network_id=p.network_id
                          AND x.kind='DELIVERY_PROBLEM' AND x.status='OPEN'
                    )
                )
            )
            ORDER BY last_event.occurred_at IS NULL, last_event.occurred_at, p.id
            LIMIT 8
            """.formatted(DISPLAY_STATE, HOLDER, HOLDER_JOINS, LATEST_EVENT);
    private static final List<DisplayState> CURRENT = List.of(DisplayState.IN_STATION, DisplayState.OUT_FOR_DELIVERY,
            DisplayState.PENDING_STATION_RETURN, DisplayState.STATION_RETURNED, DisplayState.IN_TRANSFER,
            DisplayState.AT_PICKUP_STATION, DisplayState.AWAITING_PICKUP, DisplayState.QUARANTINED);
    private static final String ON_LEAVE = """
            p.stage = 'IN_STATION' AND p.holder_kind = 'NETWORK' AND p.holder_unit_id = :unit
            AND EXISTS (SELECT 1 FROM courier_leave l WHERE l.employee_id = p.assigned_employee_id
                        AND l.status = 'ACTIVE' AND :businessDay BETWEEN l.start_date AND l.end_date)
            """;
    private static final String UNASSIGNED = """
            p.stage = 'IN_STATION' AND p.holder_kind = 'NETWORK' AND p.holder_unit_id = :unit
            AND p.address_area_id IS NOT NULL AND p.assigned_employee_id IS NULL
            AND p.active_task_event_id IS NOT NULL AND p.task_method='HOME'
            AND NOT EXISTS (SELECT 1 FROM issue_case x WHERE x.category<>'INBOUND' AND x.reported_parcel_id=p.id AND x.status='OPEN'
                AND x.kind <> 'HOME_DELIVERY_REQUESTED')
            """;
    private static final String HELD = """
            FROM parcel p WHERE p.network_id=:unit AND p.stage='OUT_FOR_DELIVERY' AND p.holder_kind='WORKER'
            """;

    // 统计和明细复用同一查询。签收归属看实际交接，不按现任负责人推算。
    enum Workload {
        READY("SELECT p.id, p.assigned_employee_id AS worker_id " + CourierPickups.ELIGIBLE_PICKUP_BASE),
        CARRYING("SELECT p.id, p.holder_employee_id AS worker_id " + HELD),
        BLOCKED("SELECT p.id, p.holder_employee_id AS worker_id " + HELD + """
                AND EXISTS (SELECT 1 FROM issue_case x WHERE x.category<>'INBOUND' AND x.reported_parcel_id=p.id
                            AND x.kind='DELIVERY_PROBLEM' AND x.status='OPEN')
                """),
        SIGNED("""
                SELECT p.id, h.from_employee_id AS worker_id FROM parcel p
                JOIN delivery_action d ON d.parcel_id=p.id AND d.row_kind='RESULT' AND d.action_kind='DELIVERED_TO_RECIPIENT'
                JOIN custody_handover h ON h.event_id=d.event_id
                WHERE p.network_id=:unit AND d.occurred_at>=:signedStart AND d.occurred_at<:signedEnd
                  AND NOT EXISTS (SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id=d.id)
                """);
        final String sql;
        Workload(String sql) { this.sql = sql; }
    }

    private static final Map<String, String> STATUS_FILTERS = Map.ofEntries(
            Map.entry("UNASSIGNED", UNASSIGNED),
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

    WaybillLookup(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result find(EmployeePrincipal employee, String waybill) {
        InboundBatches.requireNetworkStaff(employee, false);
        var parcel = jdbc.sql(SELECT + PARCELS + " AND p.waybill_no = :waybill")
                .param("unit", employee.unitId()).param("businessDay", BeijingTime.today()).param("waybill", waybill)
                .query(WaybillLookup::parcel).optional().orElseThrow(() -> new ApiProblems.Failure(
                        HttpStatus.NOT_FOUND, "WAYBILL_NOT_FOUND", "本网点查不到该运单，请核对完整单号。"));
        return results(employee.unitId(), List.of(parcel)).getFirst();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page search(EmployeePrincipal employee, String waybill, String status, String area, String q, Filter facts,
                       int page, int pageSize) {
        return search(employee, waybill, status, area, q, facts, null, false, null, null, null, page, pageSize);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page search(EmployeePrincipal employee, String waybill, String status, String area, String q, Filter facts,
                       Long assigneeWorkerId, boolean onLeaveUncollected, Long batchId,
                       Workload workload, Long workerId, int page, int pageSize) {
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
            filter.append(" AND aw.legacy_worker_id = :assigneeWorkerId");
            params.put("assigneeWorkerId", assigneeWorkerId);
        }
        var today = BeijingTime.today();
        params.put("businessDay", today);
        if (onLeaveUncollected) filter.append(" AND ").append(ON_LEAVE);
        if (batchId != null) {
            filter.append(" AND b.id = :batchId");
            params.put("batchId", batchId);
        }
        if ((workload == null) != (workerId == null)) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请选择配送员及工作项。");
        }
        if (workload != null) {
            filter.append(" AND p.id IN (SELECT job.id FROM (").append(workload.sql)
                    .append(") job JOIN employee je ON je.id=job.worker_id AND je.unit_id=:unit WHERE je.legacy_worker_id=:workerId)");
            params.put("workerId", workerId);
            params.put("signedStart", today.atStartOfDay());
            params.put("signedEnd", today.plusDays(1).atStartOfDay());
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
        var current = CURRENT.stream()
                .filter(state -> state != DisplayState.PENDING_STATION_RETURN || counts.getOrDefault(state, 0L) > 0)
                .map(state -> new Metric(counts.getOrDefault(state, 0L),
                new Filter(state, null, null))).toList();
        var today = List.of(
                new Metric(groups.stream().mapToLong(CountGroup::received).sum(), new Filter(null, Activity.RECEIVED, date)),
                new Metric(groups.stream().mapToLong(CountGroup::delivered).sum(), new Filter(null, Activity.DELIVERED, date)));

        var queue = jdbc.sql(OVERVIEW_QUEUE)
                .param("unit", employee.unitId())
                .query((row, index) -> new WorkItem(row.getString("waybill_no"),
                        DisplayState.valueOf(row.getString("display_state")),
                        QueueKind.valueOf(row.getString("queue_kind")), holder(row), row.getString("event_type"),
                        timestamp(row, "occurred_at"))).list();
        params.put("businessDay", date);
        var tasks = jdbc.sql("""
                SELECT COUNT(CASE WHEN %s THEN 1 END) AS pending,
                       COUNT(CASE WHEN %s THEN 1 END) AS unassigned,
                       COUNT(CASE WHEN %s THEN 1 END) AS on_leave
                %s
                """.formatted(STATUS_FILTERS.get("PENDING_AREA"), UNASSIGNED, ON_LEAVE, PARCELS))
                .params(params).query((row, i) -> new Tasks(row.getLong("pending"), row.getLong("unassigned"),
                        row.getLong("on_leave"))).single();
        params.put("signedStart", date.atStartOfDay());
        params.put("signedEnd", date.plusDays(1).atStartOfDay());
        var loads = "NETWORK_DISPATCHER".equals(employee.role()) ? jdbc.sql("""
                SELECT w.legacy_worker_id AS id, w.display_name,
                       EXISTS (SELECT 1 FROM courier_leave l WHERE l.employee_id=w.id AND l.status='ACTIVE'
                               AND :businessDay BETWEEN l.start_date AND l.end_date) AS on_leave,
                       (SELECT GROUP_CONCAT(a.name ORDER BY a.name SEPARATOR '、') FROM delivery_area a
                        LEFT JOIN area_substitute s ON s.area_id=a.id AND s.service_date=:businessDay
                            AND NOT EXISTS (SELECT 1 FROM courier_leave l WHERE l.employee_id=s.employee_id
                                AND l.status='ACTIVE' AND :businessDay BETWEEN l.start_date AND l.end_date)
                        WHERE a.network_id=:unit AND a.active AND COALESCE(s.employee_id,a.fixed_employee_id)=w.id) AS areas,
                       COALESCE(r.n,0) AS ready, COALESCE(c.n,0) AS carrying,
                       COALESCE(b.n,0) AS blocked, COALESCE(t.n,0) AS signed_count
                FROM employee w
                LEFT JOIN (%s) r ON r.worker_id=w.id
                LEFT JOIN (%s) c ON c.worker_id=w.id
                LEFT JOIN (%s) b ON b.worker_id=w.id
                LEFT JOIN (%s) t ON t.worker_id=w.id
                WHERE w.unit_id=:unit AND w.legacy_worker_kind='NETWORK_COURIER' AND w.employment_active
                  AND w.login_status='ACTIVE' AND w.role_code='NETWORK_COURIER'
                ORDER BY w.display_name, w.legacy_worker_id
                """.formatted(countByWorker(Workload.READY), countByWorker(Workload.CARRYING),
                        countByWorker(Workload.BLOCKED), countByWorker(Workload.SIGNED)))
                .params(params).query((row, i) -> new WorkerLoad(row.getString("id"), row.getString("display_name"),
                        row.getBoolean("on_leave"), row.getString("areas"), row.getLong("ready"),
                        row.getLong("carrying"), row.getLong("blocked"), row.getLong("signed_count"))).list() : List.<WorkerLoad>of();
        return new Overview(BeijingTime.fromDatabase(asOf), date, current, today, queue, tasks.onLeave(),
                tasks.pending(), tasks.unassigned(), loads);
    }

    private static String countByWorker(Workload workload) {
        return "SELECT worker_id, COUNT(DISTINCT id) n FROM (" + workload.sql + ") jobs GROUP BY worker_id";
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
        return parcels.stream().map(p -> new Result(Long.toString(p.id()), p.waybillNo(), p.status(),
                p.firstReceivedAt(), p.receivedBatch(), p.area(), p.pendingAreaReason(),
                expected.getOrDefault(p.id(), List.of()), events.getOrDefault(p.id(), List.of()),
                p.recipientName(), p.maskedPhone(), p.address(), p.displayState(), p.holder(),
                Long.toString(p.parcelVersion()), p.assignee())).toList();
    }

    private static Parcel parcel(ResultSet row, int index) throws SQLException {
        var received = row.getObject("received_at", LocalDateTime.class);
        String batch = row.getString("batch_id");
        String area = row.getString("address_area_id");
        String reason = row.getString("pending_area_reason");
        String assigneeId = row.getString("assignee_worker_id");
        Assignee assignee = assigneeId == null ? null : new Assignee(
                assigneeId, row.getString("assignee_worker_name"), row.getBoolean("assignee_on_leave"));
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
                    List<WorkItem> workQueue, long onLeaveUncollectedCount, long pendingAreaCount,
                    long unassignedCount, List<WorkerLoad> workers) {}
    private record Tasks(long pending, long unassigned, long onLeave) {}
    record WorkerLoad(String workerId, String name, boolean onLeave, String areas,
                      long ready, long carrying, long blocked, long signed) {}
    enum QueueKind { QUARANTINE, DELIVERY_PROBLEM }
    record WorkItem(String waybillNo, DisplayState displayState, QueueKind queueKind, Holder holder, String lastEventType,
                    OffsetDateTime lastEventAt) {}
    record Holder(String kind, String name) {}
    record Assignee(String workerId, String workerName, boolean onLeave) {}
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
                  String recipientName, String maskedPhone, String address,
                  DisplayState displayState, Holder holder, String parcelVersion, Assignee assignee) {}
    record Page(List<Result> items, int page, int pageSize, long total) {}
}

package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

import org.example.delivery.fulfillment.CourierPickupQueries.LockedParcel;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.messaging.OutboxEventService;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.CourierAttendance;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Facade & pickup write coordinator for network courier operations; read queries live in {@link CourierPickupQueries}
 * and load-return flows live in {@link CourierLoadReturns}.
 * 精简后：候领按 parcel.assigned_employee_id（片区自动分配/人工改派），本人扫码领件，
 * 本次领取用 pickup_event_id（复用事件 ID）标识，不再有草案授权、班次与趟次。
 */
@Service
public class CourierPickups {
    public static final String COMMAND = "COURIER_PICKUP";
    public static final String LOAD_RETURN_COMMAND = "COURIER_LOAD_RETURN";

    /** 可领取基础条件（不含具体配送员过滤），供批次详情等无 worker 上下文复用。 */
    static final String ELIGIBLE_PICKUP_BASE = """
            FROM parcel p
            JOIN delivery_area area ON area.id = p.address_area_id AND area.network_id = :unit AND area.active = TRUE
            JOIN employee w ON w.id = p.assigned_employee_id AND w.unit_id = :unit AND w.network_id=:unit
                                  AND w.employment_active=TRUE AND w.legacy_worker_kind='NETWORK_COURIER'
                                  AND w.role_code='NETWORK_COURIER' AND w.login_status='ACTIVE' AND w.legacy_worker_id IS NOT NULL
            JOIN inbound_receipt r ON r.active_parcel_id = p.id
            WHERE p.network_id = :unit
              AND p.active_task_event_id IS NOT NULL AND p.task_method='HOME'
              AND NOT EXISTS (SELECT 1 FROM courier_leave l WHERE l.employee_id = w.id AND l.status = 'ACTIVE'
                              AND :businessDay BETWEEN l.start_date AND l.end_date)
              AND p.stage = 'IN_STATION'
              AND p.holder_kind = 'NETWORK'
              AND p.holder_unit_id = :unit
              AND p.holder_employee_id IS NULL
              AND p.pending_area_reason IS NULL
              AND NOT EXISTS (SELECT 1 FROM issue_case q WHERE q.active_quarantine_parcel_id = p.id)
              AND NOT EXISTS (SELECT 1 FROM issue_case x WHERE x.category<>'INBOUND' AND x.reported_parcel_id = p.id
                              AND x.kind IN ('DELIVERY_PROBLEM','INTERCEPT_REFUND','REROUTE_REQUEST') AND x.status = 'OPEN')
            AND NOT EXISTS (SELECT 1 FROM transfer_item i WHERE i.active_parcel_id=p.id)
            """+" AND NOT "+TransferAuthority.unresolvedLegacyCondition("p.id");

    static final String ELIGIBLE_PICKUPS = ELIGIBLE_PICKUP_BASE + " AND p.assigned_employee_id = :worker\n";

    private final OutboxEventService outbox;
    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;
    private final ExternalIntercepts intercepts;
    private final CourierPickupQueries queries;
    private final CourierLoadReturns loadReturns;
    private final CourierAttendance attendance;

    CourierPickups(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json,
                   OutboxEventService outbox, ExternalIntercepts intercepts, CourierPickupQueries queries,
                   CourierLoadReturns loadReturns, CourierAttendance attendance) {
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
        this.intercepts = intercepts;
        this.queries = queries;
        this.loadReturns = loadReturns;
        this.attendance = attendance;
    }

    public PickupItemPage pickupItems(EmployeePrincipal employee, int page, int pageSize) {
        return queries.pickupItems(employee, page, pageSize);
    }

    public CurrentWorkResponse currentWork(EmployeePrincipal employee) {
        return queries.currentWork(employee);
    }

    public Operation operation(EmployeePrincipal employee, String key) {
        return queries.findCommittedOperation(employee, COMMAND, key, Operation.class,
                op -> op.result().originUnitId(), op -> op.result().workerId());
    }

    public LoadReturnOperation loadReturnOperation(EmployeePrincipal employee, String key) {
        return queries.findCommittedOperation(employee, LOAD_RETURN_COMMAND, key, LoadReturnOperation.class,
                op -> op.result().originUnitId(), op -> op.result().workerId());
    }

    public LoadReturnOperation loadReturn(EmployeePrincipal employee, JsonNode waybillNode, String key) {
        return loadReturns.loadReturn(employee, waybillNode, null, null, key);
    }

    public LoadReturnOperation loadReturn(EmployeePrincipal employee, JsonNode waybillNode,
                                          JsonNode reasonNode, String key) {
        return loadReturns.loadReturn(employee, waybillNode, reasonNode, null, key);
    }

    public LoadReturnOperation loadReturn(EmployeePrincipal employee, JsonNode waybillNode,
                                          JsonNode reasonNode, JsonNode receivedEventIdNode, String key) {
        return loadReturns.loadReturn(employee, waybillNode, reasonNode, receivedEventIdNode, key);
    }

    public long requireNetworkCourier(EmployeePrincipal employee) {
        return queries.requireNetworkCourier(employee);
    }

    long requireNetworkCourierRole(EmployeePrincipal employee) {
        return CourierPickupQueries.requireNetworkCourierRole(employee);
    }

    void requireLockedActiveCourier(long workerId, long unitId, Long workerAlias) {
        queries.requireLockedActiveCourier(workerId, unitId, workerAlias);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Operation pickup(EmployeePrincipal employee, JsonNode waybillNode, String key) {
        return pickup(employee, waybillNode, key, null);
    }

    Operation pickup(EmployeePrincipal employee, JsonNode waybillNode, String key, BatchScan scan) {
        long workerId = CourierPickupQueries.requireNetworkCourierRole(employee);
        OperationReceipts.requireOperationKey(key);
        String waybillNo = InboundBatches.requiredText(waybillNode, 64, "运单号");

        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new PickupFingerprint(waybillNo)));
        var operation = scan == null ? operations.reserveOperation(employee.accountId(), COMMAND, key, hash)
                : scan.reserve(operations, json, employee.accountId());
        if (operation.result() != null) {
            queries.requireNetworkCourier(employee);
            Operation replayed = json.readValue(operation.result(), Operation.class);
            CourierPickupQueries.verifyOwnership(employee, workerId,
                    replayed.result().originUnitId(), replayed.result().workerId());
            return replayed;
        }

        long unitId = employee.unitId();
        // Lock parcel first; the only other blocking lock is the courier profile row.
        var parcel = queries.lockParcelForUpdate(unitId, waybillNo)
                .orElseThrow(CourierPickups::notAuthorized);

        // Different-key re-scan of a parcel already held by this courier.
        if ("OUT_FOR_DELIVERY".equals(parcel.stage())
                && "WORKER".equals(parcel.holderKind())
                && Objects.equals(parcel.holderWorkerId(), workerId)) {
            return recordDuplicatePickup(employee, workerId, parcel, operation.id());
        }

        // 本人领件：只有现任负责人可领；待分配/他人件由调度先指派或改派。
        if (!Objects.equals(parcel.assignedWorkerId(), workerId)
            || TransferAuthority.unresolvedLegacy(jdbc,parcel.id())
            || jdbc.sql("SELECT EXISTS(SELECT 1 FROM transfer_item WHERE active_parcel_id=:parcel)")
                  .param("parcel",parcel.id()).query(Boolean.class).single()) {
            throw notAuthorized();
        }

        String nextStage = ParcelStateMachine.advance(parcel.stage(), ParcelStateMachine.Action.PICK_UP);
        if (!"NETWORK".equals(parcel.holderKind())
                || !Objects.equals(parcel.holderUnitId(), unitId)
                || parcel.holderWorkerId() != null
                || parcel.pendingAreaReason() != null
                || parcel.addressAreaId() == null) {
            throw stateConflict();
        }

        var staging = jdbc.sql("""
                SELECT area.id AS area_id, area.name AS area_name, p.task_method AS delivery_method, p.task_home_address AS home_address
                FROM inbound_receipt r
                JOIN delivery_area area ON area.id = :areaId AND area.network_id = :unit AND area.active = TRUE
                JOIN parcel p ON p.id=r.parcel_id AND p.task_method='HOME' AND p.active_task_event_id IS NOT NULL
                WHERE r.active_parcel_id = :parcel
                  AND NOT EXISTS (SELECT 1 FROM issue_case q WHERE q.active_quarantine_parcel_id = r.parcel_id)
                FOR SHARE OF r, area
                """).param("areaId", parcel.addressAreaId()).param("unit", unitId).param("parcel", parcel.id())
                .query((row, index) -> new StagingInfo(
                        new Area(row.getString("area_id"), row.getString("area_name")),
                        row.getString("delivery_method"),
                        row.getString("home_address")))
                .optional().orElseThrow(CourierPickups::stateConflict);

        if (intercepts.hasOpenIntercept(parcel.id())) {
            throw notAuthorized();
        }
        boolean openProblem = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM issue_case WHERE category<>'INBOUND' AND reported_parcel_id = :parcel
                               AND kind = 'DELIVERY_PROBLEM' AND status = 'OPEN')
                """).param("parcel", parcel.id()).query(Boolean.class).single();
        if (openProblem) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_HAS_OPEN_PROBLEM",
                    "该件有未解决配送问题，需网点处理放行后才能领取。");
        }

        queries.requireLockedActiveCourier(workerId, unitId, employee.workerId());
        LocalDateTime now = BeijingTime.now();
        if (!attendance.isEmployeeOnDuty(workerId, now.toLocalDate())) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "COURIER_NOT_ON_DUTY",
                    "今日已请假或账号停用，无法领件；请先在出勤面板恢复在岗。");
        }

        // Update parcel custody, write pickup event + handover, and record 本次领取事件 atomically.
        jdbc.sql("""
                UPDATE parcel
                SET stage = :stage, holder_kind = 'WORKER', holder_unit_id = NULL,
                    holder_employee_id = :worker, version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("worker", workerId).param("now", now).param("parcel", parcel.id()).update();

        var details = json.createObjectNode()
                .put("workerId", Long.toString(employee.workerId()))
                .put("assignedWorkerId", Long.toString(employee.workerId()));
        long eventId = events.writeEvent(employee, parcel.id(), operation.id(), now, "COURIER_PICKED_UP", details);

        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_employee_id)
                VALUES (:event, 'NETWORK', :unit, 'WORKER', :worker)
                """).param("event", eventId).param("unit", unitId).param("worker", workerId).update();

        jdbc.sql("UPDATE parcel SET pickup_event_id = :event WHERE id = :parcel")
                .param("event", eventId).param("parcel", parcel.id()).update();

        outbox.append(unitId, parcel.id(), parcel.waybillNo(), eventId, "PARCEL_PICKED_UP", 0);
        outbox.append(unitId, parcel.id(), parcel.waybillNo(), eventId, "RETENTION_CHECK_24H", 86400);

        int pickedUpCount = queries.countHeldParcels(unitId, workerId);
        var result = new PickupResult(
                "PICKED_UP",
                Long.toString(unitId),
                Long.toString(employee.workerId()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                staging.area(),
                staging.deliveryMethod(),
                staging.homeAddress(),
                BeijingTime.fromDatabase(now),
                Long.toString(employee.accountId()),
                Long.toString(eventId),
                pickedUpCount);
        Operation response = new Operation(201, result);
        operations.completeOperation(operation.id(), response, now);
        return response;
    }

    private Operation recordDuplicatePickup(EmployeePrincipal employee, long workerId, LockedParcel parcel,
                                            long operationId) {
        queries.requireLockedActiveCourier(workerId, employee.unitId(), employee.workerId());
        if (parcel.pickupEventId() == null) {
            throw stateConflict();
        }
        var existing = jdbc.sql("""
                SELECT e.occurred_at, e.actor_employee_id, p.task_method AS delivery_method, p.task_home_address AS home_address
                FROM parcel_event e
                JOIN parcel p ON p.id=e.parcel_id AND p.id=:parcel
                WHERE e.id = :event
                """).param("parcel", parcel.id()).param("event", parcel.pickupEventId())
                .query((row, index) -> new ExistingPickup(
                        BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                        row.getString("actor_employee_id"),
                        row.getString("delivery_method"),
                        row.getString("home_address")))
                .optional().orElseThrow(CourierPickups::stateConflict);

        int pickedUpCount = queries.countHeldParcels(employee.unitId(), workerId);
        Area area = parcel.addressAreaId() == null ? null
                : new Area(parcel.addressAreaId().toString(), parcel.addressAreaName());
        var result = new PickupResult(
                "ALREADY_PICKED_UP",
                Long.toString(employee.unitId()),
                Long.toString(employee.workerId()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                area,
                existing.deliveryMethod(),
                existing.homeAddress(),
                existing.pickedUpAt(),
                existing.pickedUpBy(),
                Long.toString(parcel.pickupEventId()),
                pickedUpCount);
        Operation response = new Operation(200, result);
        operations.completeOperation(operationId, response, BeijingTime.now());
        return response;
    }

    private static ApiProblems.Failure notAuthorized() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "PICKUP_NOT_AUTHORIZED",
                "该运单不是分配给你的待领件；待分配或他人负责件请先由调度指派/改派。");
    }

    private static ApiProblems.Failure stateConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                "该运单当前状态不满足领件条件，请核对网点台账。");
    }

    private record PickupFingerprint(String waybillNo) {}
    private record StagingInfo(Area area, String deliveryMethod, String homeAddress) {}
    private record ExistingPickup(OffsetDateTime pickedUpAt, String pickedUpBy,
                                  String deliveryMethod, String homeAddress) {}

    public record Area(String id, String name) {}
    public record PickupItem(String parcelId, String waybillNo, Area area, String deliveryMethod,
                             String homeAddress, String parcelVersion) {}
    public record PickupItemPage(List<PickupItem> items, int page, int pageSize, long total) {}
    public record HeldParcelItem(String parcelId, String waybillNo, Area area,
                                 String deliveryMethod, String homeAddress, String stage,
                                 OffsetDateTime pickedUpAt, String receivedEventId, int attemptCount, String outcome,
                                 String signType, String recipientPhone, String lastProblemReason) {}
    public record CurrentWorkDetail(String originUnitId, String workerId,
                                    int pickedUpCount, List<HeldParcelItem> items, List<HeldParcelItem> processedItems) {}
    public record CurrentWorkResponse(CurrentWorkDetail work) {}
    public record PickupResult(String status, String originUnitId, String workerId, String parcelId,
                               String waybillNo, Area area, String deliveryMethod, String homeAddress,
                               OffsetDateTime pickedUpAt, String pickedUpBy, String receivedEventId,
                               int pickedUpCount) {}
    public record Operation(int status, PickupResult result) {}
    public record LoadReturnResult(String status, String originUnitId, String workerId,
                                   String parcelId, String waybillNo, Area area, String parcelStage,
                                   String holderKind, String holderUnitId, String parcelVersion,
                                   OffsetDateTime returnedAt, String returnedBy,
                                   String receivedEventId, String closedEventId, int pickedUpCount,
                                   String reasonCode, boolean restorable, String assignedWorkerId) {}
    public record LoadReturnOperation(int status, LoadReturnResult result) {}
}
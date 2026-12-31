package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.example.delivery.fulfillment.CourierPickups.Area;
import org.example.delivery.fulfillment.CourierPickups.CurrentWorkDetail;
import org.example.delivery.fulfillment.CourierPickups.CurrentWorkResponse;
import org.example.delivery.fulfillment.CourierPickups.HeldParcelItem;
import org.example.delivery.fulfillment.CourierPickups.PickupItem;
import org.example.delivery.fulfillment.CourierPickups.PickupItemPage;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Read-side queries, courier profile checks, and shared lock-order row mappers for courier pickup & hold operations.
 * 去趟次后：候领按 parcel.assigned_employee_id，当前手持按 parcel.holder_employee_id + pickup_event_id（本次领取事实）。
 */
@Component
class CourierPickupQueries {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    CourierPickupQueries(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    PickupItemPage pickupItems(EmployeePrincipal employee, int page, int pageSize) {
        long workerId = requireNetworkCourier(employee);
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw InboundBatches.invalid("分页参数无效，page 须大于等于 1 且 pageSize 须在 1 到 100 之间。");
        }
        long unitId = employee.unitId();
        long offset = (page - 1L) * pageSize;
        var businessDay = BeijingTime.today();
        long total = jdbc.sql("SELECT COUNT(*) " + CourierPickups.ELIGIBLE_PICKUPS)
                .param("unit", unitId).param("worker", workerId).param("businessDay", businessDay)
                .query(Long.class).single();
        List<PickupItem> items = offset >= total ? List.of() : jdbc.sql("""
                SELECT p.id AS parcel_id, p.waybill_no, p.version AS parcel_version,
                       area.id AS area_id, area.name AS area_name,
                       p.task_method AS delivery_method, p.task_home_address AS home_address
                """ + CourierPickups.ELIGIBLE_PICKUPS
                + " ORDER BY area.name, p.waybill_no, p.id LIMIT :limit OFFSET :offset")
                .param("unit", unitId).param("worker", workerId).param("businessDay", businessDay)
                .param("limit", pageSize).param("offset", offset)
                .query((row, index) -> new PickupItem(
                        row.getString("parcel_id"),
                        row.getString("waybill_no"),
                        new Area(row.getString("area_id"), row.getString("area_name")),
                        row.getString("delivery_method"),
                        row.getString("home_address"),
                        row.getString("parcel_version")))
                .list();
        return new PickupItemPage(items, page, pageSize, total);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    CurrentWorkResponse currentWork(EmployeePrincipal employee) {
        long workerId = requireNetworkCourier(employee);
        long unitId = employee.unitId();
        LocalDate today = BeijingTime.today();
        LocalDateTime todayStart = today.atStartOfDay();
        LocalDateTime tomorrowStart = today.plusDays(1).atStartOfDay();

        var items = jdbc.sql("""
                SELECT p.id AS parcel_id, p.waybill_no,
                       p.address_area_id, p.address_area_name,
                       p.task_method AS delivery_method, p.task_home_address AS home_address,
                       p.stage, e.occurred_at AS picked_up_at, p.pickup_event_id,
                       p.recipient_phone,
                       (SELECT COUNT(*) FROM delivery_action da WHERE da.parcel_id = p.id AND da.row_kind='ATTEMPT'
                        AND da.task_event_id = p.active_task_event_id AND da.counts_as_attempt) AS attempt_count,
                       (SELECT a.reason FROM issue_case ex JOIN issue_action a ON a.issue_id=ex.id AND a.network_id=ex.network_id
                        WHERE ex.reported_parcel_id=p.id AND ex.category='DELIVERY' AND ex.kind = 'DELIVERY_PROBLEM' AND ex.status = 'OPEN'
                        AND a.action_type = 'REPORTED' ORDER BY a.id DESC LIMIT 1) AS last_problem_reason
                FROM parcel p
                JOIN parcel_event e ON e.id = p.pickup_event_id
                WHERE p.network_id = :unit
                  AND p.holder_kind = 'WORKER'
                  AND p.holder_employee_id = :worker
                  AND p.pickup_event_id IS NOT NULL
                  AND p.stage IN ('OUT_FOR_DELIVERY', 'PENDING_STATION_RETURN')
                ORDER BY e.occurred_at, p.id
                """).param("worker", workerId).param("unit", unitId)
                .query((row, index) -> {
                    String areaId = row.getString("address_area_id");
                    Area area = areaId == null ? null : new Area(areaId, row.getString("address_area_name"));
                    return new HeldParcelItem(
                            row.getString("parcel_id"),
                            row.getString("waybill_no"),
                            area,
                            row.getString("delivery_method"),
                            row.getString("home_address"),
                            row.getString("stage"),
                            BeijingTime.fromDatabase(row.getObject("picked_up_at", LocalDateTime.class)),
                            row.getString("pickup_event_id"),
                            row.getInt("attempt_count"),
                            null, null,
                            row.getString("recipient_phone"),
                            row.getString("last_problem_reason"));
                }).list();

        // 今日已处理：本人今天完成的签收/返站/回库事件（复用事件 ID，不依赖趟次明细）。
        var rawProcessed = jdbc.sql("""
                SELECT p.id AS parcel_id, p.waybill_no,
                       p.address_area_id, p.address_area_name,
                       p.task_method AS delivery_method, p.task_home_address AS home_address,
                       p.stage, e.occurred_at AS processed_at,
                       e.event_type AS outcome, dr.sign_type,
                       JSON_UNQUOTE(JSON_EXTRACT(e.details, '$.receivedEventId')) AS received_event_id,
                       (SELECT COUNT(*) FROM delivery_action da WHERE da.parcel_id = p.id AND da.row_kind='ATTEMPT'
                        AND da.task_event_id = COALESCE(dr.task_event_id,p.active_task_event_id) AND da.counts_as_attempt) AS attempt_count
                FROM parcel_event e
                JOIN parcel p ON p.id = e.parcel_id
                LEFT JOIN delivery_action dr ON dr.event_id = e.id AND dr.row_kind='RESULT' AND dr.action_kind = 'DELIVERED_TO_RECIPIENT'
                WHERE p.network_id = :unit
                  AND e.event_type IN ('DELIVERED_TO_RECIPIENT', 'STATION_RETURN_RECEIVED', 'COURIER_LOAD_RETURNED')
                  AND JSON_UNQUOTE(JSON_EXTRACT(e.details, '$.workerId')) = :worker
                  AND e.occurred_at >= :todayStart AND e.occurred_at < :tomorrowStart
                ORDER BY e.occurred_at DESC, e.id DESC
                """).param("worker", Long.toString(employee.workerId())).param("unit", unitId)
                .param("todayStart", todayStart).param("tomorrowStart", tomorrowStart)
                .query((row, index) -> {
                    String areaId = row.getString("address_area_id");
                    Area area = areaId == null ? null : new Area(areaId, row.getString("address_area_name"));
                    return new HeldParcelItem(
                            row.getString("parcel_id"),
                            row.getString("waybill_no"),
                            area,
                            row.getString("delivery_method"),
                            row.getString("home_address"),
                            row.getString("stage"),
                            BeijingTime.fromDatabase(row.getObject("processed_at", LocalDateTime.class)),
                            row.getString("received_event_id"),
                            row.getInt("attempt_count"),
                            row.getString("outcome"), row.getString("sign_type"),
                            null, null);
                }).list();

        var activeParcelIds = new HashSet<String>();
        for (var item : items) {
            activeParcelIds.add(item.parcelId());
        }
        var seenProcessed = new HashSet<String>();
        var processedItems = new ArrayList<HeldParcelItem>();
        for (var item : rawProcessed) {
            if (!activeParcelIds.contains(item.parcelId()) && seenProcessed.add(item.parcelId())) {
                processedItems.add(item);
            }
        }

        if (items.isEmpty() && processedItems.isEmpty()) {
            return new CurrentWorkResponse(null);
        }
        return new CurrentWorkResponse(new CurrentWorkDetail(
                Long.toString(unitId), Long.toString(employee.workerId()),
                items.size(), items, List.copyOf(processedItems)));
    }

    @Transactional(readOnly = true)
    <T> T findCommittedOperation(EmployeePrincipal employee, String command, String key, Class<T> type,
                                 Function<T, String> originUnitId, Function<T, String> workerIdExtractor) {
        long workerId = requireNetworkCourier(employee);
        OperationReceipts.requireOperationKey(key);
        T stored = jdbc.sql("""
                SELECT result FROM operation_receipt
                WHERE actor_type = 'EMPLOYEE' AND actor_id = :actor AND command = :command
                  AND operation_key = :key AND result IS NOT NULL
                """).param("actor", employee.accountId()).param("command", command).param("key", key)
                .query(String.class).optional()
                .map(raw -> json.readValue(raw, type))
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND",
                        "未查到这次操作的已提交结果。"));
        verifyOwnership(employee, workerId, originUnitId.apply(stored), workerIdExtractor.apply(stored));
        return stored;
    }

    static long requireNetworkCourierRole(EmployeePrincipal employee) {
        if (employee == null
                || !"NETWORK_COURIER".equals(employee.role())
                || employee.unitId() != employee.networkId()
                || employee.workerId() == null) {
            throw new SecurityException("Courier pickup operations require a network courier");
        }
        return employee.workerEmployeeId();
    }

    long requireNetworkCourier(EmployeePrincipal employee) {
        long workerId = requireNetworkCourierRole(employee);
        boolean active = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM org_unit u
                    JOIN employee w ON w.unit_id = u.id
                    WHERE u.id = :unit AND u.kind = 'NETWORK' AND u.active = TRUE
                      AND w.id=:worker AND w.network_id=:unit AND w.legacy_worker_id=:alias AND w.legacy_worker_kind='NETWORK_COURIER' AND w.role_code='NETWORK_COURIER' AND w.employment_active=TRUE AND w.login_status='ACTIVE'
                )
                """).param("unit", employee.unitId()).param("worker", workerId).param("alias", employee.workerId())
                .query(Boolean.class).single();
        if (!active) {
            throw new SecurityException("Active network courier profile is required");
        }
        return workerId;
    }

    Optional<LockedParcel> lockParcelForUpdate(long unitId, String waybillNo) {
        return jdbc.sql("""
                SELECT id, waybill_no, stage, holder_kind, holder_unit_id, holder_employee_id,
                       address_area_id, address_area_name, pending_area_reason, version,
                       assigned_employee_id, pickup_event_id
                FROM parcel
                WHERE network_id = :unit AND waybill_no = :waybill
                FOR UPDATE
                """).param("unit", unitId).param("waybill", waybillNo)
                .query((row, index) -> new LockedParcel(
                        row.getLong("id"),
                        row.getString("waybill_no"),
                        row.getString("stage"),
                        row.getString("holder_kind"),
                        row.getObject("holder_unit_id", Long.class),
                        row.getObject("holder_employee_id", Long.class),
                        row.getObject("address_area_id", Long.class),
                        row.getString("address_area_name"),
                        row.getString("pending_area_reason"),
                        row.getLong("version"),
                        row.getObject("assigned_employee_id", Long.class),
                        row.getObject("pickup_event_id", Long.class)))
                .optional();
    }

    void requireLockedActiveCourier(long workerId, long unitId, Long workerAlias) {
        boolean activeWorker = jdbc.sql("""
                SELECT w.id
                FROM employee w
                JOIN org_unit u ON u.id = w.unit_id AND u.kind = 'NETWORK' AND u.active = TRUE
                WHERE w.id = :worker AND w.unit_id = :unit AND w.network_id=:unit AND w.legacy_worker_id IS NOT NULL AND w.legacy_worker_kind='NETWORK_COURIER' AND w.role_code='NETWORK_COURIER' AND w.employment_active=TRUE
                  AND (:alias IS NULL OR w.legacy_worker_id=:alias)
                FOR UPDATE OF w
                """).param("worker", workerId).param("unit", unitId).param("alias", workerAlias).query(Long.class).optional().isPresent();
        if (!activeWorker) {
            throw new SecurityException("Active network courier profile is required");
        }
    }

    int countHeldParcels(long unitId, long workerId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM parcel
                WHERE network_id = :unit AND holder_kind = 'WORKER' AND holder_employee_id = :worker
                  AND stage IN ('OUT_FOR_DELIVERY', 'PENDING_STATION_RETURN')
                """).param("unit", unitId).param("worker", workerId).query(Integer.class).single();
    }

    static void verifyOwnership(EmployeePrincipal employee, long workerId, String originUnitId, String ownerWorkerId) {
        if (!Long.toString(employee.unitId()).equals(originUnitId)
                || !java.util.Objects.equals(employee.workerEmployeeId(), workerId)
                || !Long.toString(employee.workerId()).equals(ownerWorkerId)) {
            throw new SecurityException("Operation receipt does not belong to the current unit or worker");
        }
    }

    record LockedParcel(long id, String waybillNo, String stage, String holderKind,
                        Long holderUnitId, Long holderWorkerId, Long addressAreaId,
                        String addressAreaName, String pendingAreaReason, long version,
                        Long assignedWorkerId, Long pickupEventId) {}
}
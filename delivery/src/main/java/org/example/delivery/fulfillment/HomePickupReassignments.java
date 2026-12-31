package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.identity.EmployeeAliases;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.CourierAttendance;
import org.example.delivery.time.BeijingTime;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.example.delivery.web.ApiProblems;

/**
 * 调度对上门件的集中分配/改派（任务书 03B/04A/07A/08A）：
 * 待分配件首次指派、已分配未领走件改派，直接写 parcel.assigned_employee_id；
 * 已实领件必须先由本人扫码交回，不允许直接转人。与领件竞争只有一方成功（同一包裹行锁）。
 */
@Service
class HomePickupReassignments {
    static final String COMMAND = "HOME_PICKUP_REASSIGNMENT";
    private static final int MAX_ITEMS = 100;

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ExternalIntercepts intercepts;
    private final CourierAttendance attendance;
    private final ObjectMapper json;

    HomePickupReassignments(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events,
                            ExternalIntercepts intercepts, CourierAttendance attendance, ObjectMapper json) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.intercepts = intercepts;
        this.attendance = attendance;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result reassign(EmployeePrincipal employee, Input input, String key) {
        InboundBatches.requireNetworkStaff(employee, true);
        OperationReceipts.requireOperationKey(key);
        if (input == null) {
            throw InboundBatches.invalid("请提交改派请求参数。");
        }
        long targetWorkerId = requiredPositiveId(input.targetWorkerId(), "目标配送员");
        String reason = InboundBatches.requiredText(input.reason(), 500, "改派原因");
        var selected = parseSelection(input.items());

        long unitId = employee.unitId();
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(
                new Fingerprint(unitId, targetWorkerId, reason, selected)));
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key, hash);
        if (operation.result() != null) {
            Result replayed = json.readValue(operation.result(), Result.class);
            if (!Long.toString(unitId).equals(replayed.unitId())) {
                throw new SecurityException("Operation receipt does not belong to the current network");
            }
            return replayed;
        }

        // 按升序锁包裹。出勤按分配时读取，随后登记的请假由调度处理存量。
        var lockedParcels = new TreeMap<Long, LockedParcel>();
        for (long parcelId : selected.keySet()) {
            jdbc.sql("""
                    SELECT id, waybill_no, stage, holder_kind, holder_unit_id, holder_employee_id,
                           assigned_employee_id, pickup_event_id, version, pending_area_reason
                    FROM parcel
                    WHERE id = :parcel AND network_id = :unit
                    FOR UPDATE
                    """).param("parcel", parcelId).param("unit", unitId)
                    .query((row, idx) -> new LockedParcel(
                            row.getLong("id"),
                            row.getString("waybill_no"),
                            row.getString("stage"),
                            row.getString("holder_kind"),
                            row.getObject("holder_unit_id", Long.class),
                            row.getObject("holder_employee_id", Long.class),
                            row.getObject("assigned_employee_id", Long.class),
                            row.getObject("pickup_event_id", Long.class),
                            row.getLong("version"),
                            row.getString("pending_area_reason")))
                    .optional().ifPresent(p -> lockedParcels.put(parcelId, p));
        }

        long targetEmployeeId = EmployeeAliases.employeeForWorker(jdbc, unitId, targetWorkerId).orElseThrow(HomePickupReassignments::targetUnavailable);
        String targetWorkerName = jdbc.sql("""
                SELECT display_name FROM employee
                WHERE id=:worker AND unit_id=:unit AND network_id=:unit AND legacy_worker_kind='NETWORK_COURIER'
                  AND role_code='NETWORK_COURIER' AND employment_active=TRUE
                """).param("worker", targetEmployeeId).param("unit", unitId)
                .query(String.class).optional()
                .orElseThrow(() -> targetUnavailable());
        LocalDateTime now = BeijingTime.now();
        if (!attendance.isEmployeeOnDuty(targetEmployeeId, now.toLocalDate())) {
            throw targetUnavailable();
        }

        var reassigned = new ArrayList<ReassignedItem>();
        var failed = new ArrayList<FailedItem>();

        for (var entry : selected.entrySet()) {
            long parcelId = entry.getKey();
            var expectation = entry.getValue();
            var parcel = lockedParcels.get(parcelId);
            if (parcel == null) {
                failed.add(new FailedItem(Long.toString(parcelId), null, "PARCEL_NOT_FOUND", "本网点查不到该运单。"));
                continue;
            }
            if (expectation.expectedParcelVersion() != null && parcel.version() != expectation.expectedParcelVersion()) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "VERSION_CONFLICT",
                        "运单版本已变化，请刷新后重试。"));
                continue;
            }
            boolean stationTransfer = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM parcel_authorization
                                   WHERE parcel_id = :parcel AND kind = 'STATION_TRANSFER' AND status <> 'REVOKED')
                    """).param("parcel", parcelId).query(Boolean.class).single();
            if (stationTransfer) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_IN_STATION_TRANSFER",
                        "该运单已安排驿站分拨，不可改派上门配送员。"));
                continue;
            }
            if (parcel.pickupEventId() != null
                    || "OUT_FOR_DELIVERY".equals(parcel.stage())
                    || "WORKER".equals(parcel.holderKind())) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_ALREADY_PICKED_UP",
                        "该运单已被配送员实领，请先由本人扫码交回后再改派。"));
                continue;
            }
            if (!"IN_STATION".equals(parcel.stage())
                    || !"NETWORK".equals(parcel.holderKind())
                    || !Objects.equals(parcel.holderUnitId(), unitId)
                    || parcel.holderWorkerId() != null) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_STATE_CONFLICT",
                        "该运单当前状态或实际保管方不支持改派。"));
                continue;
            }
            if (InboundAreaMatcher.PendingReason.DELIVERY_ADDRESS_CONFLICT.name().equals(parcel.pendingAreaReason())) {
                var conflict = ManifestHomeTasks.addressConflict();
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), conflict.code(), conflict.getMessage()));
                continue;
            }
            boolean homeAgreement = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM parcel WHERE id=:parcel AND active_task_event_id IS NOT NULL AND task_method='HOME')
                    """).param("parcel", parcelId).query(Boolean.class).single();
            if (!homeAgreement) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "NOT_HOME_DELIVERY",
                        "该运单不是上门配送件，无需指派上门负责人。"));
                continue;
            }
            boolean quarantined = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM inbound_quarantine WHERE active_parcel_id = :parcel)
                    """).param("parcel", parcelId).query(Boolean.class).single();
            if (quarantined) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_QUARANTINED",
                        "该运单处于异常隔离中，不可改派。"));
                continue;
            }
            if (jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM parcel_exception WHERE parcel_id=:id
                                    AND kind='DELIVERY_PROBLEM' AND status='OPEN')
                    """).param("id", parcelId).query(Boolean.class).single()) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_HAS_OPEN_PROBLEM",
                        "该件有未处理配送问题，请先核实。"));
                continue;
            }
            if (intercepts.hasOpenIntercept(parcelId)) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_INTERCEPTED",
                        "该运单有未处理拦截，不可改派。"));
                continue;
            }
            if (Objects.equals(parcel.assignedWorkerId(), targetEmployeeId)) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "ALREADY_ASSIGNED_TO_TARGET",
                        "该运单已分配给目标配送员，无需重复改派。"));
                continue;
            }

            long nextParcelVersion = parcel.version() + 1;
            var details = json.createObjectNode()
                    .put("newWorkerId", Long.toString(targetWorkerId))
                    .put("targetWorkerName", targetWorkerName)
                    .put("reason", reason);
            if (parcel.assignedWorkerId() == null) {
                details.putNull("previousWorkerId");
            } else {
                details.put("previousWorkerId", Long.toString(EmployeeAliases.workerAlias(jdbc, unitId, parcel.assignedWorkerId())));
            }
            long eventId = events.writeEvent(employee, parcelId, operation.id(), now, "HOME_PICKUP_REASSIGNED", details);
            jdbc.sql("""
                    UPDATE parcel
                    SET assigned_employee_id = :target, assigned_event_id = :event,
                        version = :nextVersion, updated_at = :now
                    WHERE id = :parcel
                    """).param("target", targetEmployeeId).param("event", eventId)
                    .param("nextVersion", nextParcelVersion).param("now", now).param("parcel", parcelId).update();

            reassigned.add(new ReassignedItem(
                    Long.toString(parcelId),
                    parcel.waybillNo(),
                    parcel.assignedWorkerId() == null ? null : Long.toString(EmployeeAliases.workerAlias(jdbc, unitId, parcel.assignedWorkerId())),
                    Long.toString(targetWorkerId),
                    targetWorkerName,
                    Long.toString(nextParcelVersion),
                    Long.toString(eventId)));
        }

        var result = new Result(
                Long.toString(unitId),
                Long.toString(targetWorkerId),
                targetWorkerName,
                reason,
                Long.toString(employee.accountId()),
                BeijingTime.fromDatabase(now),
                reassigned.size(),
                failed.size(),
                reassigned,
                failed);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private static ApiProblems.Failure targetUnavailable() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "TARGET_WORKER_UNAVAILABLE",
                "目标配送员不存在、已停用、当日请假或不属于当前网点。");
    }

    private static TreeMap<Long, SelectionExpectation> parseSelection(List<ItemInput> items) {
        if (items == null || items.isEmpty() || items.size() > MAX_ITEMS) {
            throw InboundBatches.invalid("每次请选择 1 至 100 票需要改派的运单。");
        }
        var selected = new TreeMap<Long, SelectionExpectation>();
        for (var item : items) {
            if (item == null) {
                throw InboundBatches.invalid("请提供有效的运单改派条目。");
            }
            long parcelId = requiredPositiveId(item.parcelId(), "包裹标识");
            Long expectedParcelVersion = optionalNonNegativeId(item.expectedParcelVersion(), "包裹版本");
            // 授权版本已退役：旧客户端仍可携带，服务端以包裹版本为准。
            optionalNonNegativeId(item.expectedAuthorizationVersion(), "授权版本");
            if (selected.putIfAbsent(parcelId, new SelectionExpectation(expectedParcelVersion)) != null) {
                throw InboundBatches.invalid("同一运单不能重复提交。");
            }
        }
        return selected;
    }

    private static long requiredPositiveId(JsonNode node, String label) {
        Long value = optionalNonNegativeId(node, label);
        if (value == null || value <= 0) {
            throw InboundBatches.invalid("请提供有效的" + label + "。");
        }
        return value;
    }

    private static Long optionalNonNegativeId(JsonNode node, String label) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (text.matches("\\d{1,19}")) {
                try {
                    return Long.parseLong(text);
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
            throw InboundBatches.invalid(label + "格式无效。");
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            long value = node.asLong();
            if (value >= 0) {
                return value;
            }
        }
        throw InboundBatches.invalid(label + "格式无效。");
    }

    record Input(JsonNode targetWorkerId, JsonNode reason, List<ItemInput> items) {}
    record ItemInput(JsonNode parcelId, JsonNode expectedParcelVersion, JsonNode expectedAuthorizationVersion) {}
    private record SelectionExpectation(Long expectedParcelVersion) {}
    private record Fingerprint(long unitId, long targetWorkerId, String reason,
                               Map<Long, SelectionExpectation> items) {}
    private record LockedParcel(long id, String waybillNo, String stage, String holderKind,
                                Long holderUnitId, Long holderWorkerId, Long assignedWorkerId,
                                Long pickupEventId, long version, String pendingAreaReason) {}
    record ReassignedItem(String parcelId, String waybillNo, String previousWorkerId, String newWorkerId,
                          String newWorkerName, String parcelVersion, String eventId) {}
    record FailedItem(String parcelId, String waybillNo, String code, String message) {}
    record Result(String unitId, String targetWorkerId, String targetWorkerName, String reason,
                  String reassignedBy, OffsetDateTime reassignedAt, int reassignedCount, int failedCount,
                  List<ReassignedItem> reassigned, List<FailedItem> failed) {}
}
package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.example.delivery.fulfillment.CourierPickupQueries.LockedParcel;
import org.example.delivery.fulfillment.CourierPickups.Area;
import org.example.delivery.fulfillment.CourierPickups.LoadReturnOperation;
import org.example.delivery.fulfillment.CourierPickups.LoadReturnResult;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.identity.EmployeeAliases;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.CourierAttendance;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 本人扫码一次回库（B3/B4）：交回入口只有配送员本人，按运单 + 本次领取事件键办理，
 * 普通回库直接完成、负责人保留、当天可复领；不再有趟次、班次与「明日再派」日期锁。
 */
@Component
class CourierLoadReturns {
    static final String OUTCOME_LOAD_RETURNED = "LOAD_RETURNED";
    static final String REASON_LOAD_RETURN = "LOAD_RETURN";
    /** 普通回库（含滞留统计原因）：当天可复领，不形成问题件。 */
    private static final Set<String> NORMAL_REASONS = Set.of(REASON_LOAD_RETURN, "UNDELIVERED_TODAY", "RECIPIENT_RESCHEDULE");
    /** 问题回库：复用六个配送失败原因，进入问题列表，未解决前不可直接再领。 */
    private static final Set<String> PROBLEM_REASONS = Set.of(
            "RECIPIENT_UNREACHABLE", "ACCESS_BLOCKED", "RECIPIENT_REFUSED",
            "WRONG_PHONE", "WRONG_ADDRESS", "RECIPIENT_REQUESTED_STATION");
    private static final String EVENT_LOAD_RETURNED = "COURIER_LOAD_RETURNED";

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;
    private final ExternalIntercepts intercepts;
    private final CourierPickupQueries queries;
    private final CourierAttendance attendance;
    private final DeliveryProblems problems;

    CourierLoadReturns(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json,
                       ExternalIntercepts intercepts, CourierPickupQueries queries, CourierAttendance attendance,
                       DeliveryProblems problems) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
        this.intercepts = intercepts;
        this.queries = queries;
        this.attendance = attendance;
        this.problems = problems;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    LoadReturnOperation loadReturn(EmployeePrincipal employee, JsonNode waybillNode,
                                   JsonNode reasonNode, JsonNode receivedEventIdNode, String key) {
        long workerId = queries.requireNetworkCourier(employee);
        OperationReceipts.requireOperationKey(key);
        String waybillNo = InboundBatches.requiredText(waybillNode, 64, "运单号");
        String reasonCode = normalizeLoadReturnReason(reasonNode);
        Long expectedReceivedEventId = optionalPositiveId(receivedEventIdNode, "领件事件标识");

        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new LoadReturnFingerprint(
                waybillNo, REASON_LOAD_RETURN.equals(reasonCode) ? null : reasonCode, expectedReceivedEventId)));
        var operation = operations.reserveOperation(employee.accountId(), CourierPickups.LOAD_RETURN_COMMAND, key, hash);
        if (operation.result() != null) {
            LoadReturnOperation replayed = json.readValue(operation.result(), LoadReturnOperation.class);
            CourierPickupQueries.verifyOwnership(employee, workerId,
                    replayed.result().originUnitId(), replayed.result().workerId());
            return replayed;
        }

        long unitId = employee.unitId();
        // Lock order: parcel -> employee (与领件一致)。
        var parcel = queries.lockParcelForUpdate(unitId, waybillNo)
                .orElseThrow(CourierLoadReturns::loadReturnNotAuthorized);
        queries.requireLockedActiveCourier(workerId, unitId, employee.workerId());

        // 重复回库：件已回到本网点且无新的本次领取。
        if ("IN_STATION".equals(parcel.stage())
                && "NETWORK".equals(parcel.holderKind())
                && Objects.equals(parcel.holderUnitId(), unitId)
                && parcel.holderWorkerId() == null
                && parcel.pickupEventId() == null) {
            return recordDuplicateLoadReturn(employee, workerId, parcel, expectedReceivedEventId, operation.id());
        }

        if (!"WORKER".equals(parcel.holderKind())
                || parcel.holderUnitId() != null
                || !Objects.equals(parcel.holderWorkerId(), workerId)
                || parcel.pickupEventId() == null) {
            throw loadReturnNotAuthorized();
        }
        // 旧请求保护：变更保管前必须匹配本次领取，旧键重放和已回库查询不写实物，避免延迟到达的旧请求误退新领件。
        if (!Objects.equals(expectedReceivedEventId, parcel.pickupEventId())) {
            throw loadReturnStateConflict();
        }

        String nextStage = ParcelStateMachine.advance(parcel.stage(), ParcelStateMachine.Action.RETURN_LOAD);

        boolean quarantined = jdbc.sql("SELECT EXISTS (SELECT 1 FROM issue_case WHERE active_quarantine_parcel_id = :parcel)")
                .param("parcel", parcel.id()).query(Boolean.class).single();
        if (quarantined) {
            throw loadReturnStateConflict();
        }
        // 仅终态事实（已签收/已返站/已回库）阻止再次回库；受阻登记（DELIVERY_FAILED）与问题处理
        // 不是实物交接，受阻件仍由本人持有，可按实际原因扫码交回（任务书 15C/2.3/T08）。
        boolean hasDeliveryOrReturnEvent = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM parcel_event
                    WHERE parcel_id = :parcel AND id > :receivedEventId
                      AND event_type IN ('DELIVERED_TO_RECIPIENT', 'STATION_RETURN_RECEIVED', 'COURIER_LOAD_RETURNED')
                )
                """).param("parcel", parcel.id()).param("receivedEventId", parcel.pickupEventId())
                .query(Boolean.class).single();
        if (hasDeliveryOrReturnEvent) {
            throw loadReturnStateConflict();
        }

        LocalDateTime now = BeijingTime.now();
        boolean isProblem = PROBLEM_REASONS.contains(reasonCode);
        boolean openProblem = problems.hasOpen(parcel.id());
        if (!isProblem && openProblem) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_HAS_OPEN_PROBLEM",
                    "该件有未解决配送问题，请按问题回库或先由网点处理，不能用普通回库覆盖。");
        }
        boolean restorable = !isProblem && !openProblem
                && Objects.equals(parcel.assignedWorkerId(), workerId)
                && attendance.isEmployeeOnDuty(workerId, now.toLocalDate())
                && !intercepts.hasOpenIntercept(parcel.id());

        long nextParcelVersion = parcel.version() + 1;
        jdbc.sql("""
                UPDATE parcel
                SET stage = :stage, holder_kind = 'NETWORK', holder_unit_id = :unit,
                    holder_employee_id = NULL, pickup_event_id = NULL, version = :nextVersion, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("unit", unitId).param("nextVersion", nextParcelVersion)
                .param("now", now).param("parcel", parcel.id()).update();

        var details = json.createObjectNode()
                .put("workerId", Long.toString(employee.workerId()))
                .put("receivedEventId", Long.toString(parcel.pickupEventId()))
                .put("reasonCode", reasonCode)
                .put("restorable", restorable)
                .put("problem", isProblem);
        if (parcel.assignedWorkerId() != null) {
            details.put("assignedWorkerId", Long.toString(EmployeeAliases.workerAlias(jdbc, employee.networkId(), parcel.assignedWorkerId())));
        }
        long closedEventId = events.writeEvent(employee, parcel.id(), operation.id(), now,
                EVENT_LOAD_RETURNED, details);
        if (isProblem) {
            problems.open(employee, parcel.id(), unitId, reasonCode, nextStage, closedEventId, now);
        }

        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_employee_id, to_kind, to_unit_id)
                VALUES (:event, 'WORKER', :worker, 'NETWORK', :unit)
                """).param("event", closedEventId).param("worker", workerId).param("unit", unitId).update();

        int pickedUpCount = queries.countHeldParcels(unitId, workerId);
        Area area = parcel.addressAreaId() == null ? null
                : new Area(parcel.addressAreaId().toString(), parcel.addressAreaName());
        var result = new LoadReturnResult(
                OUTCOME_LOAD_RETURNED,
                Long.toString(unitId),
                Long.toString(employee.workerId()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                area,
                "IN_STATION",
                "NETWORK",
                Long.toString(unitId),
                Long.toString(nextParcelVersion),
                BeijingTime.fromDatabase(now),
                Long.toString(employee.accountId()),
                Long.toString(parcel.pickupEventId()),
                Long.toString(closedEventId),
                pickedUpCount,
                reasonCode,
                restorable,
                parcel.assignedWorkerId() == null ? null : Long.toString(EmployeeAliases.workerAlias(jdbc, employee.networkId(), parcel.assignedWorkerId())));
        LoadReturnOperation response = new LoadReturnOperation(200, result);
        operations.completeOperation(operation.id(), response, now);
        return response;
    }

    private LoadReturnOperation recordDuplicateLoadReturn(EmployeePrincipal employee, long workerId,
                                                          LockedParcel parcel, Long expectedReceivedEventId,
                                                          long operationId) {
        var latest = jdbc.sql("""
                SELECT id, occurred_at, actor_employee_id,
                       JSON_UNQUOTE(JSON_EXTRACT(details, '$.workerId')) AS worker_id,
                       JSON_UNQUOTE(JSON_EXTRACT(details, '$.receivedEventId')) AS received_event_id,
                       JSON_UNQUOTE(JSON_EXTRACT(details, '$.reasonCode')) AS reason_code
                FROM parcel_event
                WHERE parcel_id = :parcel AND event_type = 'COURIER_LOAD_RETURNED'
                ORDER BY id DESC LIMIT 1
                """).param("parcel", parcel.id())
                .query((row, index) -> new ClosedStamp(
                        row.getLong("id"),
                        BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                        row.getString("actor_employee_id"),
                        row.getString("worker_id"),
                        row.getString("received_event_id"),
                        row.getString("reason_code")))
                .optional().orElseThrow(CourierLoadReturns::loadReturnStateConflict);
        if (!Long.toString(employee.workerId()).equals(latest.workerId())) {
            throw loadReturnNotAuthorized();
        }
        if (expectedReceivedEventId != null
                && !Long.toString(expectedReceivedEventId).equals(latest.receivedEventId())) {
            throw loadReturnStateConflict();
        }
        int pickedUpCount = queries.countHeldParcels(employee.unitId(), workerId);
        Area area = parcel.addressAreaId() == null ? null
                : new Area(parcel.addressAreaId().toString(), parcel.addressAreaName());
        var result = new LoadReturnResult(
                "ALREADY_LOAD_RETURNED",
                Long.toString(employee.unitId()),
                Long.toString(employee.workerId()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                area,
                parcel.stage(),
                parcel.holderKind(),
                parcel.holderUnitId() == null ? null : parcel.holderUnitId().toString(),
                Long.toString(parcel.version()),
                latest.occurredAt(),
                latest.actorEmployeeId(),
                latest.receivedEventId(),
                Long.toString(latest.id()),
                pickedUpCount,
                latest.reasonCode() == null || latest.reasonCode().isBlank() ? REASON_LOAD_RETURN : latest.reasonCode(),
                false,
                parcel.assignedWorkerId() == null ? null : Long.toString(EmployeeAliases.workerAlias(jdbc, employee.networkId(), parcel.assignedWorkerId())));
        LoadReturnOperation response = new LoadReturnOperation(200, result);
        operations.completeOperation(operationId, response, BeijingTime.now());
        return response;
    }

    static Long optionalPositiveId(JsonNode node, String label) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (!text.matches("[1-9][0-9]{0,18}")) {
                throw InboundBatches.invalid(label + "格式无效。");
            }
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ignored) {
                throw InboundBatches.invalid(label + "超出范围。");
            }
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            long value = node.asLong();
            if (value > 0) {
                return value;
            }
        }
        throw InboundBatches.invalid(label + "须为正整数或十进制字符串。");
    }

    private static String normalizeLoadReturnReason(JsonNode reasonNode) {
        if (reasonNode == null || reasonNode.isNull()) {
            return REASON_LOAD_RETURN;
        }
        String reason = InboundBatches.requiredText(reasonNode, 32, "回库原因");
        if (!NORMAL_REASONS.contains(reason) && !PROBLEM_REASONS.contains(reason)) {
            throw InboundBatches.invalid("请选择有效的回库原因。");
        }
        return reason;
    }

    private static ApiProblems.Failure loadReturnNotAuthorized() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "LOAD_RETURN_NOT_AUTHORIZED",
                "当前无权对该运单办理回库；只有本人手持件可由本人扫码交回。");
    }

    private static ApiProblems.Failure loadReturnStateConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                "该运单当前状态不满足回库条件，请核对当前派件与网点台账。");
    }

    private record LoadReturnFingerprint(String waybillNo,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String reasonCode,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) Long receivedEventId) {}
    private record ClosedStamp(long id, OffsetDateTime occurredAt, String actorEmployeeId,
                               String workerId, String receivedEventId, String reasonCode) {}
}
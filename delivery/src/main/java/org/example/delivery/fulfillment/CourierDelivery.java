package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.example.delivery.governance.BusinessMetrics;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.identity.EmployeeAliases;
import org.example.delivery.messaging.OutboxEventService;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class CourierDelivery {
    private static final Set<String> FAILURE_REASONS = Set.of(
            "RECIPIENT_UNREACHABLE", "ACCESS_BLOCKED", "RECIPIENT_REFUSED",
            "WRONG_PHONE", "WRONG_ADDRESS", "RECIPIENT_REQUESTED_STATION");

    private final OutboxEventService outbox;
    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final CourierPickups pickups;
    private final ObjectMapper json;
    private final DeliveryProofService proofs;
    private final BusinessMetrics metrics;
    private final DeliveryProblems problems;

    CourierDelivery(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events,
                    CourierPickups pickups, ObjectMapper json, OutboxEventService outbox,
                    DeliveryProofService proofs, BusinessMetrics metrics, DeliveryProblems problems) {
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.pickups = pickups;
        this.json = json;
        this.proofs = proofs;
        this.metrics = metrics;
        this.problems = problems;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result deliver(EmployeePrincipal employee, long parcelId, JsonNode signType, JsonNode proofUrl,
                          String key, JsonNode receivedEventId) {
        return record(employee, pickups.requireNetworkCourierRole(employee), parcelId, key, Action.DELIVERED,
                normalizeSignType(signType), null, proofKey(proofUrl),
                CourierLoadReturns.optionalPositiveId(receivedEventId, "领件事件标识"));
    }

    Result deliver(EmployeePrincipal employee, long parcelId, JsonNode signType, String key, BatchScan scan) {
        return record(employee, pickups.requireNetworkCourierRole(employee), parcelId, key, Action.DELIVERED,
                normalizeSignType(signType), scan, null, scan.receivedEventId());
    }

    static String normalizeSignType(JsonNode input) {
        if (input == null || input.isNull()) return "SELF";
        String type = InboundBatches.requiredText(input, 32, "签收类型");
        if (!Set.of("SELF", "FAMILY", "GUARD").contains(type)) throw InboundBatches.invalid("请选择有效的签收类型。");
        return type;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result fail(EmployeePrincipal employee, long parcelId, JsonNode reasonNode, String key, JsonNode receivedEventId) {
        return fail(employee, parcelId, reasonNode, key, null, CourierLoadReturns.optionalPositiveId(receivedEventId, "领件事件标识"));
    }

    Result fail(EmployeePrincipal employee, long parcelId, JsonNode reasonNode, String key, BatchScan scan) {
        return fail(employee, parcelId, reasonNode, key, scan, scan.receivedEventId());
    }

    private Result fail(EmployeePrincipal employee, long parcelId, JsonNode reasonNode, String key, BatchScan scan, Long receivedEventId) {
        long worker = pickups.requireNetworkCourierRole(employee);
        String reason = InboundBatches.requiredText(reasonNode, 32, "失败原因");
        if (!FAILURE_REASONS.contains(reason)) {
            throw InboundBatches.invalid("请选择有效的到场投递失败原因。");
        }
        return record(employee, worker, parcelId, key, Action.FAILED, reason, scan, null, receivedEventId);
    }

    private Result record(EmployeePrincipal employee, Long courier, long parcelId, String key,
                          Action action, String reason, BatchScan scan, String proofUrl, Long receivedEventId) {
        if (parcelId <= 0) {
            throw InboundBatches.invalid("包裹标识无效。");
        }
        OperationReceipts.requireOperationKey(key);
        long unit = employee.unitId();
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new Fingerprint(parcelId,
                action == Action.DELIVERED && "SELF".equals(reason) ? null : reason, proofUrl, receivedEventId)));
        var operation = scan == null ? operations.reserveOperation(employee.accountId(), action.eventType, key, hash)
                : scan.reserve(operations, json, employee.accountId());
        if (operation.result() != null) {
            if (courier != null) {
                pickups.requireNetworkCourier(employee);
            }
            Result replay = json.readValue(operation.result(), Result.class);
            if (!replay.originUnitId().equals(Long.toString(unit))
                    || (courier != null && !replay.workerId().equals(Long.toString(employee.workerId())))) {
                throw notFound();
            }
            return replay;
        }

        var parcel = jdbc.sql("""
                SELECT waybill_no, stage, holder_kind, holder_employee_id, pickup_event_id
                FROM parcel WHERE id = :parcel AND network_id = :unit FOR UPDATE
                """).param("parcel", parcelId).param("unit", unit)
                .query((row, index) -> new LockedParcel(row.getString("waybill_no"), row.getString("stage"),
                        row.getString("holder_kind"), row.getObject("holder_employee_id", Long.class),
                        row.getObject("pickup_event_id", Long.class)))
                .optional().orElseThrow(CourierDelivery::notFound);
        if (courier != null && !Objects.equals(courier, parcel.workerId())) {
            throw notFound();
        }
        String nextStage = ParcelStateMachine.advance(parcel.stage(), action.transition);
        if (!"WORKER".equals(parcel.holderKind()) || parcel.workerId() == null) {
            throw stateConflict();
        }
        long worker = parcel.workerId();

        // 与领件/回库一致的锁序：包裹行锁 + 本网点有效配送员校验。
        pickups.requireLockedActiveCourier(worker, unit, courier == null ? null : employee.workerId());
        // 本次领取事实（复用事件 ID）；无有效领取记录不允许派送/失败。
        if (receivedEventId == null || !receivedEventId.equals(parcel.pickupEventId())) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT", "领件记录已变化或缺失，请刷新手持清单后核实。");
        }
        if (problems.requiresReview(parcelId)) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "DELIVERY_REVIEW_REQUIRED", "该件需网点核实，请交回网点处理。");
        }
        var agreement = jdbc.sql("""
                SELECT active_task_event_id AS id, task_home_address AS home_address, task_revision FROM parcel
                WHERE id=:parcel AND task_method='HOME' AND active_task_event_id IS NOT NULL
                """).param("parcel", parcelId)
                .query((row, index) -> new Agreement(row.getLong("id"), row.getString("home_address"), row.getLong("task_revision"))).optional();
        if (agreement.isEmpty()) {
            throw stateConflict();
        }

        LocalDateTime now = BeijingTime.now();
        String workerAlias = Long.toString(EmployeeAliases.workerAlias(jdbc, unit, worker));
        var details = json.createObjectNode().put("workerId", workerAlias)
                .put("receivedEventId", Long.toString(parcel.pickupEventId()));
        if (action == Action.DELIVERED) {
            details.put("signType", reason);
        } else if (reason != null) {
            details.put("reasonCode", reason);
        }
        Long proofId = action == Action.DELIVERED ? proofs.validateAttachable(unit, parcelId, proofUrl) : null;
        long eventId = events.writeEvent(employee, parcelId, operation.id(), now, action.eventType, details);
        jdbc.sql("""
                UPDATE parcel SET stage = :stage, holder_kind = :holder, holder_unit_id = NULL,
                    holder_employee_id = :holderWorker, version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("holder", action.holder)
                .param("holderWorker", action == Action.FAILED ? worker : null)
                .param("now", now).param("parcel", parcelId).update();

        if (action == Action.FAILED) {
            long agreementId = agreement.orElseThrow().id();
            int attempts = jdbc.sql("""
                    SELECT COUNT(*) FROM delivery_action
                    WHERE parcel_id = :parcel AND row_kind='ATTEMPT' AND task_event_id = :agreement AND counts_as_attempt
                    """).param("parcel", parcelId).param("agreement", agreementId).query(Integer.class).single();
            jdbc.sql("""
                    INSERT INTO delivery_action (network_id,parcel_id,event_id,row_kind,action_kind,task_event_id,task_revision,
                        pickup_event_id,attempt_key,attempt_no,occurred_at,reason_code,counts_as_attempt)
                    VALUES (:network,:parcel,:event,'ATTEMPT','FAILED',:agreement,:revision,:pickup,:key,:number,:now,:reason,TRUE)
                    """).param("network", unit).param("parcel", parcelId).param("agreement", agreementId)
                    .param("revision", agreement.orElseThrow().revision()).param("pickup", parcel.pickupEventId()).param("key", Long.toString(operation.id())).param("number", attempts + 1).param("now", now)
                    .param("reason", reason).param("event", eventId).update();
            // 受阻仍由本人持有，可继续派送；登记未解决问题供回库分流与两岗处理。
            problems.open(employee, parcelId, unit, reason, nextStage, eventId, now);
        } else {
            problems.resolveOpenForParcel(employee, parcelId, operation.id(), now, "签收完成，自动关闭配送问题。");
            jdbc.sql("""
                    INSERT INTO delivery_action (network_id,parcel_id,event_id,row_kind,action_kind,task_event_id,task_revision,
                        pickup_event_id,destination_snapshot,occurred_at,sign_type,proof_id,legacy_proof_ref)
                    VALUES (:network,:parcel,:event,'RESULT',:kind,:task,:revision,:pickup,:address,:now,:signType,:proofId,:proof)
                    """).param("network", unit).param("parcel", parcelId).param("event", eventId).param("kind", action.eventType)
                    .param("task", agreement.orElseThrow().id()).param("revision", agreement.orElseThrow().revision())
                    .param("pickup", parcel.pickupEventId()).param("address", agreement.orElseThrow().homeAddress()).param("now", now)
                    .param("signType", reason).param("proofId", proofId).param("proof", proofUrl).update();
            jdbc.sql("""
                    INSERT INTO custody_handover (event_id, from_kind, from_employee_id, to_kind, to_unit_id)
                    VALUES (:event, 'WORKER', :worker, 'RECIPIENT', NULL)
                    """).param("event", eventId).param("worker", worker).update();
            // 签收终态结束本次领取。
            jdbc.sql("UPDATE parcel SET pickup_event_id = NULL WHERE id = :parcel")
                    .param("parcel", parcelId).update();
        }
        var result = new Result(Long.toString(parcelId), parcel.waybillNo(),
                Long.toString(unit), workerAlias, action.eventType, nextStage, action.holder,
                BeijingTime.fromDatabase(now), action == Action.DELIVERED ? null : reason,
                action == Action.DELIVERED ? reason : null);
        operations.completeOperation(operation.id(), result, now);
        outbox.append(unit, parcelId, parcel.waybillNo(), eventId, switch (action) {
            case DELIVERED -> "PARCEL_DELIVERED";
            case FAILED -> "PARCEL_DELIVERY_FAILED";
        }, 0);
        if (action == Action.DELIVERED) {
            metrics.recordCourierDelivered(unit);
        } else if (action == Action.FAILED) {
            metrics.recordCourierFailed(unit);
        }
        return result;
    }

    private static ApiProblems.Failure notFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可操作的包裹。");
    }

    private static ApiProblems.Failure stateConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT", "包裹当前状态不允许此操作。");
    }

    private enum Action {
        DELIVERED("DELIVERED_TO_RECIPIENT", ParcelStateMachine.Action.DELIVER, "RECIPIENT"),
        FAILED("DELIVERY_FAILED", ParcelStateMachine.Action.FAIL_DELIVERY, "WORKER");

        final String eventType;
        final ParcelStateMachine.Action transition;
        final String holder;

        Action(String eventType, ParcelStateMachine.Action transition, String holder) {
            this.eventType = eventType;
            this.transition = transition;
            this.holder = holder;
        }
    }

    private static String proofKey(JsonNode value) {
        if (value == null || value.isNull()) return null;
        String clean = InboundBatches.requiredText(value, 255, "妥投凭证对象键");
        if (java.util.Arrays.stream(clean.split("/", -1)).anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))
                || !clean.matches("[A-Za-z0-9._/\\-]+")) {
            throw InboundBatches.invalid("请检查妥投凭证对象键格式。");
        }
        return clean;
    }

    private record Fingerprint(long parcelId, String reasonCode,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String proofUrl,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Long receivedEventId) {}
    private record LockedParcel(String waybillNo, String stage, String holderKind, Long workerId, Long pickupEventId) {}
    private record Agreement(long id, String homeAddress, long revision) {}

    public record Result(String parcelId, String waybillNo, String originUnitId, String workerId,
                         String eventType, String parcelStage, String holderKind, OffsetDateTime occurredAt,
                         String reasonCode, String signType) {}
}

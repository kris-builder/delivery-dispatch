package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.example.delivery.eta.TripEta;
import org.example.delivery.governance.BusinessMetrics;
import org.example.delivery.identity.EmployeePrincipal;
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
    private static final Set<String> FAILURE_REASONS = Set.of("RECIPIENT_UNREACHABLE", "ACCESS_BLOCKED");

    private final OutboxEventService outbox;
    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final CourierPickups pickups;
    private final ObjectMapper json;
    private final TripEta eta;
    private final DeliveryProofService proofs;
    private final BusinessMetrics metrics;

    CourierDelivery(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events,
                    CourierPickups pickups, ObjectMapper json, TripEta eta, OutboxEventService outbox,
                    DeliveryProofService proofs, BusinessMetrics metrics) {
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.pickups = pickups;
        this.json = json;
        this.eta = eta;
        this.proofs = proofs;
        this.metrics = metrics;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result deliver(EmployeePrincipal employee, long parcelId, String key) {
        return deliver(employee, parcelId, null, key);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result deliver(EmployeePrincipal employee, long parcelId, JsonNode signType, String key) {
        return deliver(employee, parcelId, signType, null, key);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result deliver(EmployeePrincipal employee, long parcelId, JsonNode signType, JsonNode proofUrl, String key) {
        long worker = pickups.requireNetworkCourierRole(employee);
        return record(employee, worker, parcelId, key, Action.DELIVERED, normalizeSignType(signType), null,
                proofKey(proofUrl));
    }

    Result deliver(EmployeePrincipal employee, long parcelId, JsonNode signType, String key, BatchScan scan) {
        long worker = pickups.requireNetworkCourierRole(employee);
        return record(employee, worker, parcelId, key, Action.DELIVERED, normalizeSignType(signType), scan, null);
    }

    static String normalizeSignType(JsonNode input) {
        if (input == null || input.isNull()) return "SELF";
        String type = InboundBatches.requiredText(input, 32, "签收类型");
        if (!Set.of("SELF", "FAMILY", "GUARD").contains(type)) throw InboundBatches.invalid("请选择有效的签收类型。");
        return type;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result fail(EmployeePrincipal employee, long parcelId, JsonNode reasonNode, String key) {
        return fail(employee, parcelId, reasonNode, key, null);
    }

    Result fail(EmployeePrincipal employee, long parcelId, JsonNode reasonNode, String key, BatchScan scan) {
        long worker = pickups.requireNetworkCourierRole(employee);
        String reason = InboundBatches.requiredText(reasonNode, 32, "失败原因");
        if (!FAILURE_REASONS.contains(reason)) {
            throw InboundBatches.invalid("请选择有效的到场投递失败原因。");
        }
        return record(employee, worker, parcelId, key, Action.FAILED, reason, scan, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result receive(EmployeePrincipal employee, long parcelId, String key) {
        InboundReceipts.requireOperator(employee);
        return record(employee, null, parcelId, key, Action.RETURNED, null, null, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result scanReturn(EmployeePrincipal employee, JsonNode waybillNode, String key) {
        InboundReceipts.requireOperator(employee);
        String waybill = InboundBatches.requiredText(waybillNode, 64, "运单号");
        long parcelId = jdbc.sql("SELECT id FROM parcel WHERE network_id = :unit AND waybill_no = :waybill")
                .param("unit", employee.unitId()).param("waybill", waybill)
                .query(Long.class).optional().orElseThrow(CourierDelivery::notFound);
        return record(employee, null, parcelId, key, Action.RETURNED, null, null, null);
    }

    private Result record(EmployeePrincipal employee, Long courier, long parcelId, String key,
                          Action action, String reason, BatchScan scan, String proofUrl) {
        if (parcelId <= 0) {
            throw InboundBatches.invalid("包裹标识无效。");
        }
        OperationReceipts.requireOperationKey(key);
        long unit = employee.unitId();
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new Fingerprint(parcelId,
                action == Action.DELIVERED && "SELF".equals(reason) ? null : reason, proofUrl)));
        var operation = scan == null ? operations.reserveOperation(employee.accountId(), action.eventType, key, hash)
                : scan.reserve(operations, json, employee.accountId());
        if (operation.result() != null) {
            if (courier != null) {
                pickups.requireNetworkCourier(employee);
            }
            Result replay = json.readValue(operation.result(), Result.class);
            if (!replay.originUnitId().equals(Long.toString(unit))
                    || (courier != null && !replay.workerId().equals(courier.toString()))) {
                throw notFound();
            }
            return replay;
        }

        var parcel = jdbc.sql("""
                SELECT waybill_no, stage, holder_kind, holder_worker_id
                FROM parcel WHERE id = :parcel AND network_id = :unit FOR UPDATE
                """).param("parcel", parcelId).param("unit", unit)
                .query((row, index) -> new LockedParcel(row.getString("waybill_no"), row.getString("stage"),
                        row.getString("holder_kind"), row.getObject("holder_worker_id", Long.class)))
                .optional().orElseThrow(CourierDelivery::notFound);
        if (courier != null && !Objects.equals(courier, parcel.workerId())) {
            throw notFound();
        }
        String nextStage = ParcelStateMachine.advance(parcel.stage(), action.transition);
        if (!"WORKER".equals(parcel.holderKind()) || parcel.workerId() == null) {
            throw stateConflict();
        }
        long worker = parcel.workerId();

        // Same relative lock order as pickup, load return and trip closure.
        // Courier writes combine the row lock and active network/courier check into one query;
        // operator station-return keeps its independent lock so departed couriers' parcels can still be recovered.
        if (courier != null) {
            pickups.requireLockedActiveCourier(worker, unit);
        } else {
            jdbc.sql("SELECT id FROM worker_profile WHERE id = :worker FOR UPDATE")
                    .param("worker", worker).query(Long.class).single();
        }
        long tripId = jdbc.sql("""
                SELECT t.id FROM delivery_trip t JOIN trip_parcel tp ON tp.trip_id=t.id
                WHERE tp.active_parcel_id=:parcel AND t.worker_id=:worker AND t.origin_unit_id=:unit
                    AND t.status IN ('OPEN','ROLLED_OVER') FOR UPDATE OF t
                """).param("worker", worker).param("unit", unit).param("parcel", parcelId)
                .query(Long.class).optional().orElseThrow(CourierDelivery::stateConflict);
        long tripParcelId = jdbc.sql("""
                SELECT id FROM trip_parcel WHERE trip_id = :trip AND active_parcel_id = :parcel FOR UPDATE
                """).param("trip", tripId).param("parcel", parcelId)
                .query(Long.class).optional().orElseThrow(CourierDelivery::stateConflict);
        var agreement = jdbc.sql("""
                SELECT id, home_address FROM delivery_agreement WHERE active_parcel_id = :parcel AND method = 'HOME'
                """).param("parcel", parcelId)
                .query((row, index) -> new Agreement(row.getLong("id"), row.getString("home_address"))).optional();
        if (action != Action.RETURNED && agreement.isEmpty()) {
            throw stateConflict();
        }

        LocalDateTime now = BeijingTime.now();
        var details = json.createObjectNode().put("tripId", Long.toString(tripId))
                .put("tripParcelId", Long.toString(tripParcelId));
        if (action == Action.DELIVERED) {
            details.put("signType", reason);
        } else if (reason != null) {
            details.put("reasonCode", reason);
        }
        if (action == Action.DELIVERED && proofUrl != null) {
            proofs.validateAttachable(unit, parcelId, proofUrl);
        }
        long eventId = events.writeEvent(employee, parcelId, operation.id(), now, action.eventType, details);
        Long holderUnit = action == Action.RETURNED ? unit : null;
        jdbc.sql("""
                UPDATE parcel SET stage = :stage, holder_kind = :holder, holder_unit_id = :holderUnit,
                    holder_worker_id = :holderWorker, version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("holder", action.holder)
                .param("holderUnit", holderUnit).param("holderWorker", action == Action.FAILED ? worker : null)
                .param("now", now).param("parcel", parcelId).update();

        if (action == Action.FAILED) {
            long agreementId = agreement.orElseThrow().id();
            int attempts = jdbc.sql("""
                    SELECT COUNT(*) FROM delivery_attempt
                    WHERE parcel_id = :parcel AND agreement_id = :agreement AND counts_as_attempt
                    """).param("parcel", parcelId).param("agreement", agreementId).query(Integer.class).single();
            jdbc.sql("""
                    INSERT INTO delivery_attempt (parcel_id, agreement_id, trip_parcel_id, attempt_key, attempt_no,
                                                  attempted_at, result_code, reason_code, counts_as_attempt, event_id)
                    VALUES (:parcel, :agreement, :tripParcel, :key, :number, :now, 'FAILED', :reason, TRUE, :event)
                    """).param("parcel", parcelId).param("agreement", agreementId).param("tripParcel", tripParcelId)
                    .param("key", Long.toString(operation.id())).param("number", attempts + 1).param("now", now)
                    .param("reason", reason).param("event", eventId).update();
        } else {
            if (action == Action.DELIVERED) {
                jdbc.sql("""
                        INSERT INTO delivery_result (parcel_id, event_id, kind, destination_snapshot, completed_at, sign_type, proof_url)
                        VALUES (:parcel, :event, :kind, :address, :now, :signType, :proof)
                        """).param("parcel", parcelId).param("event", eventId).param("kind", action.eventType)
                        .param("address", agreement.orElseThrow().homeAddress()).param("now", now)
                        .param("signType", reason).param("proof", proofUrl).update();
            }
            jdbc.sql("""
                    INSERT INTO custody_handover (event_id, from_kind, from_worker_id, to_kind, to_unit_id)
                    VALUES (:event, 'WORKER', :worker, :holder, :unit)
                    """).param("event", eventId).param("worker", worker)
                    .param("holder", action.holder).param("unit", holderUnit).update();
            jdbc.sql("UPDATE trip_parcel SET closed_event_id = :event, outcome = :outcome WHERE id = :tripParcel")
                    .param("event", eventId).param("outcome", action.eventType).param("tripParcel", tripParcelId).update();
            eta.parcelChanged(tripId, parcelId, now);
            if (pickups.closeIfSettled(tripId, now)) {
                eta.invalidate(tripId, now);
            }
        }
        if (action == Action.FAILED) {
            eta.parcelChanged(tripId, parcelId, now);
        }
        var result = new Result(Long.toString(parcelId), parcel.waybillNo(), Long.toString(tripId),
                Long.toString(unit), Long.toString(worker), action.eventType, nextStage, action.holder,
                BeijingTime.fromDatabase(now), action == Action.DELIVERED ? null : reason,
                action == Action.DELIVERED ? reason : null);
        operations.completeOperation(operation.id(), result, now);
        outbox.append(unit, parcelId, parcel.waybillNo(), eventId, switch (action) {
            case DELIVERED -> "PARCEL_DELIVERED";
            case FAILED -> "PARCEL_DELIVERY_FAILED";
            case RETURNED -> "PARCEL_RETURNED_TO_STATION";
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
        FAILED("DELIVERY_FAILED", ParcelStateMachine.Action.FAIL_DELIVERY, "WORKER"),
        RETURNED("STATION_RETURN_RECEIVED", ParcelStateMachine.Action.RECEIVE_FAILED_RETURN, "NETWORK");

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
                               @JsonInclude(JsonInclude.Include.NON_NULL) String proofUrl) {}
    private record LockedParcel(String waybillNo, String stage, String holderKind, Long workerId) {}
    private record Agreement(long id, String homeAddress) {}

    public record Result(String parcelId, String waybillNo, String tripId, String originUnitId, String workerId,
                         String eventType, String parcelStage, String holderKind, OffsetDateTime occurredAt,
                         String reasonCode, String signType) {}
}

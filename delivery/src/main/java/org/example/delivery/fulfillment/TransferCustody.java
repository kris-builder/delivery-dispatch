package org.example.delivery.fulfillment;

import java.time.LocalDateTime;

import org.example.delivery.fulfillment.ParcelStateMachine.Action;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.redis.ReadCache;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class TransferCustody {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final InboundReceipts events;
    private final ReadCache cache;

    TransferCustody(JdbcClient jdbc, ObjectMapper json, InboundReceipts events, ReadCache cache) {
        this.cache = cache;
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    public long send(Audit audit, CheckedParcel checked) {
        return transfer(audit, checked, "STATION_TRANSFER_SENT", Action.SEND_TO_STATION,
                new Holder("NETWORK", audit.network(), null, null), new Holder("WORKER", null, audit.driver(), null));
    }

    public long receive(Audit audit, CheckedParcel checked, long point) {
        return transfer(audit, checked, "STATION_TRANSFER_RECEIVED", Action.RECEIVE_AT_STATION,
                new Holder("WORKER", null, audit.driver(), null), new Holder("PICKUP_STATION", null, null, point));
    }

    private long transfer(Audit audit, CheckedParcel checked, String type, Action action, Holder from, Holder to) {
        var details = details(audit).put("transferItemId", Long.toString(checked.item()));
        if (checked.approval() != null) {
            details.put("approvalId", Long.toString(checked.approval().id())).put("inPersonInspection", true)
                    .put("approvalActionId", Long.toString(checked.approval().actionId()))
                    .put("priorEvidence", checked.approval().evidence());
        }
        if (checked.evidence() != null) {
            details.put("evidence", checked.evidence());
        }
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO parcel_event
                    (parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details, trace_id)
                VALUES (:parcel,:type,:actor,:unit,:operation,:now,:details, :traceId)
                """).param("parcel", checked.parcel()).param("type", type).param("actor", audit.actor())
                .param("unit", audit.unit()).param("operation", audit.operation()).param("now", audit.now())
                .param("traceId", TraceContext.current())
                .param("details", json.writeValueAsString(details)).update(key, "id");
        cache.invalidateAfterCommit("parcel:" + checked.parcel());
        long event = key.getKey().longValue();
        move(checked.parcel(), event, action, from, to,
                checked.approval() == null ? "NORMAL" : "IN_PERSON_INSPECTION", audit.now());
        return event;
    }

    public long recordCarry(EmployeePrincipal actor, long parcel, long operation, LocalDateTime now, ObjectNode details) {
        return events.writeEvent(actor, parcel, operation, now, "TRANSFER_RETURN_CARRIED", details);
    }

    public long returnToNetwork(EmployeePrincipal actor, long driver, long parcel, long operation,
                                LocalDateTime now, ObjectNode details, String condition) {
        long event = events.writeEvent(actor, parcel, operation, now, "TRANSFER_RETURN_RECEIVED", details);
        move(parcel, event, Action.RECEIVE_TRANSFER_RETURN, new Holder("WORKER", null, driver, null),
                new Holder("NETWORK", actor.unitId(), null, null), condition, now);
        return event;
    }

    void giveToRecipient(long parcel, long point, long event, String condition, LocalDateTime now) {
        move(parcel, event, Action.STATION_PICKUP, new Holder("PICKUP_STATION", null, null, point),
                new Holder("RECIPIENT", null, null, null), condition, now);
    }

    private void move(long parcel, long event, Action action, Holder from, Holder to,
                      String condition, LocalDateTime now) {
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, from_worker_id, from_point_id, to_kind, to_unit_id,
                    to_worker_id, to_point_id, condition_code)
                VALUES (:event,:fromKind,:fromUnit,:fromWorker,:fromPoint,:toKind,:toUnit,:toWorker,:toPoint,:condition)
                """).param("event", event).param("fromKind", from.kind()).param("fromUnit", from.unit())
                .param("fromWorker", from.worker()).param("fromPoint", from.point()).param("toKind", to.kind()).param("toUnit", to.unit())
                .param("toWorker", to.worker()).param("toPoint", to.point())
                .param("condition", condition).update();
        jdbc.sql("""
                UPDATE parcel SET stage=:stage, holder_kind=:kind, holder_unit_id=:unit, holder_worker_id=:worker,
                                  holder_point_id=:point, updated_at=:now, version=version+1 WHERE id=:parcel
                """).param("stage", ParcelStateMachine.target(action)).param("kind", to.kind()).param("unit", to.unit()).param("worker", to.worker())
                .param("point", to.point()).param("now", now).param("parcel", parcel).update();
    }

    public long reject(Audit audit, Long parcel, Long handover, String type, String observedWaybill, String evidence) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO parcel_exception (network_id,parcel_id,transfer_batch_id,kind,discovered_phase,
                    discovered_unit_id,last_handover_event_id,responsible_unit_id,responsible_worker_id,
                    handling_unit_id,status,discovered_at)
                VALUES (:network,:parcel,:batch,:type,'STATION_ARRIVAL',:unit,:handover,:network,:worker,:network,'OPEN',:now)
                """).param("network", audit.network()).param("parcel", parcel).param("batch", audit.batch())
                .param("type", type).param("unit", audit.unit()).param("handover", handover)
                .param("worker", parcel == null ? null : audit.driver()).param("now", audit.now()).update(key, "id");
        long exception = key.getKey().longValue();
        var details = details(audit);
        if (observedWaybill != null) {
            details.put("observedWaybillNo", observedWaybill);
        }
        jdbc.sql("""
                INSERT INTO exception_action (exception_id,action_type,actor_id,acted_at,reason,details)
                VALUES (:exception,'STATION_ARRIVAL_REJECTED',:actor,:now,:reason,:details)
                """).param("exception", exception).param("actor", audit.actor()).param("now", audit.now())
                .param("reason", evidence).param("details", json.writeValueAsString(details)).update();
        return exception;
    }

    private ObjectNode details(Audit audit) {
        return json.createObjectNode().put("batchId", Long.toString(audit.batch()))
                .put("driverId", Long.toString(audit.driver()))
                .put("driverEmployeeId", Long.toString(audit.driverActor()))
                .put("driverConfirmationId", Long.toString(audit.confirmation()));
    }

    public record Audit(long batch, long network, long driver, long actor, long unit, long operation,
                        long confirmation, long driverActor, LocalDateTime now) {}
    public record Approval(long id, long actionId, String evidence) {}
    public record CheckedParcel(long parcel, long item, String evidence, Approval approval) {}
    private record Holder(String kind, Long unit, Long worker, Long point) {}
}

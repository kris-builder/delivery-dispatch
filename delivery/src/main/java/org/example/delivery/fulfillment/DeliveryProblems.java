package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * 上门配送问题件（任务书 14A/18B/2.3）：受阻与问题回库复用 issue_case/issue_action，
 * kind=DELIVERY_PROBLEM。调度员与操作员均可查看与处理，同一问题只生效一次；放行后恢复可领。
 * 改派仍走调度改派入口，核实退回/破损/驿站沿用既有流程，不在此处另造状态机。
 */
@Service
public class DeliveryProblems {
    public static final String KIND = "DELIVERY_PROBLEM";
    private static final String RESOLVE_COMMAND = "DELIVERY_PROBLEM_RESOLVE";

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;

    DeliveryProblems(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
    }

    public boolean hasOpen(long parcel) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM issue_case WHERE reported_parcel_id=:parcel AND category='DELIVERY' AND kind=:kind AND status='OPEN')
                """).param("parcel", parcel).param("kind", KIND).query(Boolean.class).single();
    }

    // 任一未结问题涉及拒收、地址、电话或交付约定时，后续一般原因不能覆盖核实要求。
    boolean requiresReview(long parcel) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM issue_case x JOIN issue_action a ON a.issue_id=x.id AND a.network_id=x.network_id
                    WHERE x.reported_parcel_id=:parcel AND x.category='DELIVERY' AND x.kind=:kind AND x.status='OPEN'
                      AND a.action_type = 'REPORTED' AND a.reason NOT IN ('RECIPIENT_UNREACHABLE', 'ACCESS_BLOCKED'))
                """).param("parcel", parcel).param("kind", KIND).query(Boolean.class).single();
    }

    /** 调用方已持包裹行锁。登记/更新一个未解决配送问题，保留原因与发现阶段。 */
    public long open(EmployeePrincipal employee, long parcel, long unit, String reason, String phase,
                     long eventId, LocalDateTime now) {
        var existing = jdbc.sql("""
                SELECT id FROM issue_case WHERE reported_parcel_id=:parcel AND category='DELIVERY' AND kind=:kind AND status='OPEN'
                ORDER BY id DESC LIMIT 1 FOR UPDATE
                """).param("parcel", parcel).param("kind", KIND).query(Long.class).optional();
        long reportOperation = jdbc.sql("""
                SELECT operation_receipt_id FROM parcel_event WHERE id=:event AND parcel_id=:parcel AND actor_employee_id=:actor
                """).param("event",eventId).param("parcel",parcel).param("actor",employee.accountId()).query(Long.class).single();
        long exceptionId = existing.orElseGet(() -> {
            var inserted = new GeneratedKeyHolder();
            jdbc.sql("""
                    INSERT INTO issue_case (network_id,category,kind,reported_parcel_id,linked_parcel_id,discovered_phase,
                        discovered_unit_id,handling_unit_id,status,discovered_at,reporter_employee_id,reported_at,report_operation_id)
                    VALUES (:unit,'DELIVERY',:kind,:parcel,:parcel,:phase,:unit,:unit,'OPEN',:now,:actor,:now,:operation)
                    """).param("unit",unit).param("parcel",parcel).param("kind",KIND).param("phase",phase).param("now",now)
                    .param("actor",employee.accountId()).param("operation",reportOperation).update(inserted,"id");
            return inserted.getKey().longValue();
        });
        jdbc.sql("""
                INSERT INTO issue_action (network_id,issue_id,event_id,action_type,actor_employee_id,acted_at,
                                          operation_receipt_id,reason,details,resolved_parcel_id)
                VALUES (:unit,:exception,:event,'REPORTED',:actor,:now,:operation,:reason,:details,:parcel)
                """).param("unit",unit).param("exception",exceptionId).param("event",eventId)
                .param("actor",employee.accountId()).param("now",now).param("operation",reportOperation).param("parcel",parcel)
                .param("reason",reason)
                .param("details",json.writeValueAsString(json.createObjectNode().put("reasonCode",reason))).update();
        return exceptionId;
    }

    /** 签收时关闭该件未解决配送问题，避免遗留待办。调用方已持包裹行锁。 */
    public void resolveOpenForParcel(EmployeePrincipal employee, long parcel, long operationId, LocalDateTime now, String note) {
        var open = jdbc.sql("""
                SELECT id FROM issue_case WHERE reported_parcel_id=:parcel AND category='DELIVERY' AND kind=:kind AND status='OPEN' FOR UPDATE
                """).param("parcel", parcel).param("kind", KIND).query(Long.class).list();
        for (long exceptionId : open) {
            close(exceptionId, employee, parcel, operationId, now, "AUTO_RESOLVED", note);
        }
    }

    /** 两岗人工处理：调度员/操作员放行或记录处理结果，只生效一次。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ResolveResult resolve(EmployeePrincipal employee, long exceptionId, String resultNote, String key) {
        requireDispatcherOrOperator(employee);
        OperationReceipts.requireOperationKey(key);
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new ResolveFingerprint(exceptionId, resultNote)));
        var operation = operations.reserveOperation(employee.accountId(), RESOLVE_COMMAND, key, hash);
        if (operation.result() != null) {
            return json.readValue(operation.result(), ResolveResult.class);
        }
        long network = employee.unitId();
        long parcel = jdbc.sql("""
                SELECT reported_parcel_id FROM issue_case WHERE id=:exception AND network_id=:network AND category='DELIVERY'
                  AND kind=:kind AND reported_parcel_id IS NOT NULL
                """).param("exception",exceptionId).param("network",network).param("kind",KIND)
                .query(Long.class).optional().orElseThrow(this::notFound);
        var waybill = jdbc.sql("""
                SELECT waybill_no FROM parcel WHERE id=:parcel AND network_id=:network
                  AND stage='IN_STATION' AND holder_kind='NETWORK' AND holder_unit_id=:network FOR UPDATE
                """).param("parcel",parcel).param("network",network).query(String.class).optional().orElseThrow(this::notFound);
        var exception = jdbc.sql("""
                SELECT id,reported_parcel_id,status FROM issue_case WHERE id=:exception AND category='DELIVERY'
                  AND kind=:kind AND network_id=:network AND reported_parcel_id=:parcel FOR UPDATE
                """).param("exception",exceptionId).param("kind",KIND).param("network",network).param("parcel",parcel)
                .query((row,i) -> new LockedException(row.getLong("id"),row.getLong("reported_parcel_id"),
                        row.getString("status"),waybill)).optional().orElseThrow(this::notFound);
        if (!"OPEN".equals(exception.status())) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "EXCEPTION_ALREADY_RESOLVED",
                    "该问题已被处理，无需重复操作。");
        }
        String note = InboundBatches.requiredText(resultNote, 500, "处理结果");
        LocalDateTime now = BeijingTime.now();
        long eventId = close(exception.id(), employee, exception.parcelId(), operation.id(), now,
                "RESOLVED", note);
        var result = new ResolveResult(Long.toString(exception.id()), Long.toString(exception.parcelId()),
                exception.waybillNo(), "RESOLVED", Long.toString(employee.accountId()),
                BeijingTime.fromDatabase(now), Long.toString(eventId));
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private long close(long exceptionId, EmployeePrincipal employee, long parcel, long operationId, LocalDateTime now,
                       String actionType, String note) {
        int closed = jdbc.sql("""
                UPDATE issue_case SET status='RESOLVED',version=version+1 WHERE id=:exception AND network_id=:network
                  AND category='DELIVERY' AND reported_parcel_id=:parcel AND status='OPEN'
                """).param("exception",exceptionId).param("network",employee.networkId()).param("parcel",parcel).update();
        if (closed != 1) throw new ApiProblems.Failure(HttpStatus.CONFLICT,"EXCEPTION_ALREADY_RESOLVED","该问题件已被处理。");
        long eventId = events.writeEvent(employee, parcel, operationId, now, "DELIVERY_PROBLEM_RESOLVED",
                json.createObjectNode().put("exceptionId", Long.toString(exceptionId)).put("note", note));
        jdbc.sql("""
                INSERT INTO issue_action (network_id,issue_id,event_id,action_type,actor_employee_id,acted_at,
                    operation_receipt_id,reason,details,result_status,resolved_parcel_id)
                VALUES (:network,:exception,:event,:action,:actor,:now,:operation,:note,:details,'RESOLVED',:parcel)
                """).param("network",employee.networkId()).param("exception",exceptionId).param("event",eventId)
                .param("action",actionType).param("actor",employee.accountId()).param("now",now)
                .param("operation",operationId).param("note",note).param("parcel",parcel)
                .param("details",json.writeValueAsString(json.createObjectNode().put("note",note))).update();
        return eventId;
    }

    private ApiProblems.Failure notFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND,"EXCEPTION_NOT_FOUND","本网点查不到该问题件。");
    }

    private void requireDispatcherOrOperator(EmployeePrincipal employee) {
        String role = employee.role();
        if (!"NETWORK_DISPATCHER".equals(role) && !"NETWORK_OPERATOR".equals(role)) {
            throw new SecurityException("Only dispatchers or operators may handle delivery problems");
        }
    }

    public List<ProblemItem> list(EmployeePrincipal employee) {
        requireDispatcherOrOperator(employee);
        return jdbc.sql("""
                SELECT e.id, p.waybill_no, e.status, e.discovered_phase, e.discovered_at,
                       w.legacy_worker_id AS assigned_worker_id, w.display_name AS worker_name,
                       (SELECT a.reason FROM issue_action a WHERE a.issue_id=e.id AND a.network_id=e.network_id
                          ORDER BY a.id DESC LIMIT 1) AS last_reason
                FROM issue_case e JOIN parcel p ON p.id=e.reported_parcel_id
                LEFT JOIN employee w ON w.id = p.assigned_employee_id AND w.unit_id=p.network_id
                WHERE e.network_id=:unit AND e.category='DELIVERY' AND e.kind=:kind AND e.status='OPEN'
                  AND p.network_id=:unit AND p.stage='IN_STATION' AND p.holder_kind='NETWORK' AND p.holder_unit_id=:unit
                ORDER BY e.discovered_at DESC, e.id DESC
                """).param("unit", employee.unitId()).param("kind", KIND)
                .query((row, i) -> new ProblemItem(Long.toString(row.getLong("id")), row.getString("waybill_no"),
                        row.getString("status"), row.getString("discovered_phase"),
                        BeijingTime.fromDatabase(row.getObject("discovered_at", LocalDateTime.class)),
                        row.getObject("assigned_worker_id", Long.class) == null ? null
                                : Long.toString(row.getLong("assigned_worker_id")),
                        row.getString("worker_name"), row.getString("last_reason"))).list();
    }

    private record LockedException(long id, long parcelId, String status, String waybillNo) {}
    private record ResolveFingerprint(long exceptionId, String resultNote) {}
    public record ResolveResult(String exceptionId, String parcelId, String waybillNo, String status,
                                String resolvedBy, java.time.OffsetDateTime resolvedAt, String eventId) {}
    public record ProblemItem(String exceptionId, String waybillNo, String status, String discoveredPhase,
                              java.time.OffsetDateTime discoveredAt, String assignedWorkerId, String workerName,
                              String lastReason) {}
}
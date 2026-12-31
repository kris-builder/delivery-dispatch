package org.example.delivery.fulfillment;

import java.time.LocalDateTime;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.identity.EmployeeAliases;
import org.example.delivery.station.CourierAttendance;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * 上门件负责人分配（任务书 10A/12A）：入库定位到片区后，按「当日替班（在岗）→ 片区固定负责人（在岗）」
 * 直接把负责人写到 parcel.assigned_employee_id；缺人则保持待分配，不阻断入库。
 * 重复扫码不重新分配，也不覆盖人工改派结果。
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class HomeAssignments {
    private final JdbcClient jdbc;
    private final HomeStagingCandidates candidates;
    private final CourierAttendance attendance;
    private final InboundReceipts events;
    private final ExternalIntercepts intercepts;
    private final ObjectMapper json;

    HomeAssignments(JdbcClient jdbc, HomeStagingCandidates candidates, CourierAttendance attendance,
                    InboundReceipts events, ExternalIntercepts intercepts, ObjectMapper json) {
        this.jdbc = jdbc;
        this.candidates = candidates;
        this.attendance = attendance;
        this.events = events;
        this.intercepts = intercepts;
        this.json = json;
    }

    /** 调用方已持包裹行锁。仅在尚无负责人时按片区生效负责人分配。 */
    void assignOnInbound(EmployeePrincipal employee, long batch, long parcel, long operation, LocalDateTime now) {
        boolean assigned = jdbc.sql("SELECT assigned_employee_id IS NOT NULL FROM parcel WHERE id = :parcel")
                .param("parcel", parcel).query(Boolean.class).single();
        if (assigned || TransferAuthority.unresolvedLegacy(jdbc,parcel)) {
            return;
        }
        var candidate = candidates.lockConfirmed(employee.unitId(), batch, parcel);
        if (candidate.isEmpty() || intercepts.hasOpenIntercept(parcel)) {
            return;
        }
        long areaId = Long.parseLong(candidate.get().area().id());
        Long worker = attendance.effectiveWorkerEmployeeId(areaId, now.toLocalDate());
        if (worker == null) {
            return; // 待分配：片区当日无在岗负责人，入库照常成功。
        }
        assign(employee, parcel, worker, areaId, operation, now, "HOME_ASSIGNED");
    }

    /** 人工改派/补分：无条件覆盖负责人（调用方负责权限与状态校验）。 */
    public void reassign(EmployeePrincipal employee, long parcel, long worker, long areaId,
                         long operation, LocalDateTime now) {
        assign(employee, parcel, worker, areaId, operation, now, "HOME_REASSIGNED");
    }

    private void assign(EmployeePrincipal employee, long parcel, long worker, long areaId,
                        long operation, LocalDateTime now, String eventType) {
        var details = json.createObjectNode()
                .put("workerId", Long.toString(EmployeeAliases.workerAlias(jdbc, employee.networkId(), worker)))
                .put("areaId", Long.toString(areaId));
        long eventId = events.writeEvent(employee, parcel, operation, now, eventType, details);
        jdbc.sql("""
                UPDATE parcel SET assigned_employee_id = :worker, assigned_event_id = :event, updated_at = :now
                WHERE id = :parcel
                """).param("worker", worker).param("event", eventId).param("now", now).param("parcel", parcel).update();
    }
}
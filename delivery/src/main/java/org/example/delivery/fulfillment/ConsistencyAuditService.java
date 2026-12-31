package org.example.delivery.fulfillment;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only cross-domain consistency audit across parcel stage, custody holder,
 * active transfer authority, pickup/task projections, delivery actions, outbox events and settlement ledger.
 */
@Service
public class ConsistencyAuditService {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;

    private final JdbcClient jdbc;

    ConsistencyAuditService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AuditReport audit(EmployeePrincipal employee, String waybillNo, Integer limit) {
        InboundBatches.requireNetworkStaff(employee, false);
        String cleanWaybill = null;
        if (waybillNo != null && !waybillNo.isBlank()) {
            cleanWaybill = waybillNo.strip();
            if (cleanWaybill.length() > 64) {
                throw invalid();
            }
        }
        int effectiveLimit = limit == null ? DEFAULT_LIMIT : limit;
        if (effectiveLimit < 1 || effectiveLimit > MAX_LIMIT) {
            throw invalid();
        }
        long network = employee.unitId();
        var scope = new HashMap<String, Object>();
        scope.put("network", network);
        scope.put("waybill", cleanWaybill);
        scope.put("limit", effectiveLimit);

        long checkedParcels = jdbc.sql("""
                SELECT COUNT(*) FROM parcel p
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                """).params(scope).query(Long.class).single();

        var anomalies = new ArrayList<Anomaly>();
        checkStageHolderInvariants(scope, anomalies);
        checkDeliveredResultInvariants(scope, anomalies);
        checkDeliveredSettlementInvariants(scope, anomalies);
        checkDuplicateDeliveryFees(scope, anomalies);
        checkTripCustodyInvariants(scope, anomalies);
        checkAuthorizationCustodyInvariants(scope, anomalies);
        checkTaskProjectionInvariants(scope, anomalies);
        checkReadyProjectionInvariants(scope, anomalies);

        int errorCount = (int) anomalies.stream().filter(a -> "ERROR".equals(a.severity())).count();
        int pendingAsyncCount = (int) anomalies.stream().filter(a -> "PENDING_ASYNC".equals(a.severity())).count();
        return new AuditReport(Long.toString(network), cleanWaybill, checkedParcels, errorCount, pendingAsyncCount,
                errorCount == 0 && pendingAsyncCount == 0, BeijingTime.fromDatabase(BeijingTime.now()), anomalies);
    }

    private void checkStageHolderInvariants(Map<String, Object> scope, List<Anomaly> out) {
        // Use NULL-safe <=> and COALESCE(..., FALSE) to prevent SQL three-valued logic from hiding NULL holder anomalies.
        var rows = jdbc.sql("""
                SELECT p.id, p.waybill_no, p.stage, p.holder_kind, p.holder_unit_id, p.holder_employee_id, p.holder_station_id
                FROM parcel p
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                  AND NOT COALESCE((
                    (p.stage IN ('EXPECTED', 'RETURNED_UPSTREAM', 'DAMAGED_CLOSED')
                        AND p.holder_kind IS NULL AND p.holder_unit_id IS NULL
                        AND p.holder_employee_id IS NULL AND p.holder_station_id IS NULL)
                    OR (p.stage IN ('IN_STATION', 'STATION_RETURNED', 'QUARANTINED', 'IN_TRANSFER')
                        AND p.holder_kind <=> 'NETWORK' AND p.holder_unit_id <=> p.network_id
                        AND p.holder_employee_id IS NULL AND p.holder_station_id IS NULL)
                    OR (p.stage IN ('OUT_FOR_DELIVERY', 'PENDING_STATION_RETURN')
                        AND p.holder_kind <=> 'WORKER' AND p.holder_employee_id IS NOT NULL
                        AND p.holder_unit_id IS NULL AND p.holder_station_id IS NULL)
                    OR (p.stage = 'AT_PICKUP_STATION'
                        AND p.holder_kind <=> 'PICKUP_STATION' AND p.holder_station_id IS NOT NULL
                        AND p.holder_unit_id IS NULL AND p.holder_employee_id IS NULL)
                    OR (p.stage = 'DELIVERED'
                        AND p.holder_kind <=> 'RECIPIENT'
                        AND p.holder_unit_id IS NULL AND p.holder_employee_id IS NULL AND p.holder_station_id IS NULL)
                  ), FALSE)
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "STAGE_HOLDER_MISMATCH", "ERROR", rs.getString("id"), rs.getString("waybill_no"),
                "stage=" + rs.getString("stage") + ", holder_kind=" + rs.getString("holder_kind")
                        + ", unit=" + rs.getObject("holder_unit_id")
                        + ", employee_id=" + rs.getObject("holder_employee_id")
                        + ", point=" + rs.getObject("holder_station_id")))
                .list();
        out.addAll(rows);
    }

    private void checkDeliveredResultInvariants(Map<String, Object> scope, List<Anomaly> out) {
        var deliveredMismatch = jdbc.sql("""
                SELECT p.id, p.waybill_no,
                       (SELECT COUNT(*) FROM delivery_action dr
                        WHERE dr.parcel_id = p.id
                          AND dr.row_kind='RESULT' AND dr.action_kind IN ('DELIVERED_TO_RECIPIENT', 'STATION_PICKED_UP')
                          AND NOT EXISTS (
                              SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id = dr.id
                          )) AS result_count
                FROM parcel p
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                  AND p.stage = 'DELIVERED'
                HAVING result_count <> 1
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "DELIVERED_RESULT_MISMATCH", "ERROR", rs.getString("id"), rs.getString("waybill_no"),
                "DELIVERED 包裹终态交付记录数为 " + rs.getInt("result_count") + "（预期为 1）"))
                .list();
        out.addAll(deliveredMismatch);

        var nonDeliveredTerminalResult = jdbc.sql("""
                SELECT p.id, p.waybill_no, p.stage
                FROM parcel p
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                  AND p.stage <> 'DELIVERED'
                  AND EXISTS (
                      SELECT 1 FROM delivery_action dr
                      WHERE dr.parcel_id = p.id
                        AND dr.row_kind='RESULT' AND dr.action_kind IN ('DELIVERED_TO_RECIPIENT', 'STATION_PICKED_UP')
                        AND NOT EXISTS (
                            SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id = dr.id
                        )
                  )
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "DELIVERED_RESULT_MISMATCH", "ERROR", rs.getString("id"), rs.getString("waybill_no"),
                "非 DELIVERED 包裹（stage=" + rs.getString("stage") + "）却存在有效终态交付记录。"))
                .list();
        out.addAll(nonDeliveredTerminalResult);
    }

    private void checkDeliveredSettlementInvariants(Map<String, Object> scope, List<Anomaly> out) {
        var rows = jdbc.sql("""
                SELECT p.id, p.waybill_no,
                       EXISTS (
                           SELECT 1 FROM outbox_event o
                           WHERE o.network_id = p.network_id AND o.parcel_id = p.id
                             AND o.event_type = 'PARCEL_DELIVERED' AND o.status = 'PENDING'
                       ) AS has_pending_outbox
                FROM delivery_action dr
                JOIN parcel p ON p.id = dr.parcel_id
                JOIN custody_handover ch ON ch.event_id = dr.event_id
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                  AND p.stage = 'DELIVERED'
                  AND dr.row_kind='RESULT' AND dr.action_kind = 'DELIVERED_TO_RECIPIENT'
                  AND NOT EXISTS (SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id = dr.id)
                  AND ch.from_kind = 'WORKER' AND ch.from_employee_id IS NOT NULL
                  AND NOT EXISTS (
                      SELECT 1 FROM settlement_ledger l
                      WHERE l.network_id = p.network_id AND l.parcel_id = p.id AND l.waybill_no = p.waybill_no
                        AND l.beneficiary_employee_id = ch.from_employee_id
                        AND l.biz_type IN ('DELIVERY_FEE', 'RECONCILE_COMPENSATION')
                  )
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> {
            boolean pending = rs.getBoolean("has_pending_outbox");
            return new Anomaly(
                    pending ? "DELIVERED_PENDING_SETTLEMENT_OUTBOX" : "DELIVERED_MISSING_SETTLEMENT",
                    pending ? "PENDING_ASYNC" : "ERROR",
                    rs.getString("id"), rs.getString("waybill_no"),
                    pending ? "包裹已签收，存在待投递的 PARCEL_DELIVERED 发件箱消息，派费尚未异步入账。"
                            : "配送员已妥投但缺少派费/对账补差流水，且无待投递发件箱消息。");
        }).list();
        out.addAll(rows);
    }

    private void checkDuplicateDeliveryFees(Map<String, Object> scope, List<Anomaly> out) {
        var rows = jdbc.sql("""
                SELECT l.parcel_id, l.waybill_no, COUNT(*) AS fee_count
                FROM settlement_ledger l
                WHERE l.network_id = :network
                  AND (:waybill IS NULL OR l.waybill_no = :waybill)
                  AND l.biz_type IN ('DELIVERY_FEE', 'RECONCILE_COMPENSATION')
                GROUP BY l.parcel_id, l.waybill_no
                HAVING COUNT(*) > 1
                ORDER BY l.parcel_id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "DUPLICATE_DELIVERY_FEE", "ERROR", rs.getString("parcel_id"), rs.getString("waybill_no"),
                "同一运单存在 " + rs.getInt("fee_count") + " 笔派费/补差入账记录。"))
                .list();
        out.addAll(rows);
    }

    private void checkTripCustodyInvariants(Map<String, Object> scope, List<Anomaly> out) {
        var missingPickup = jdbc.sql("""
                SELECT p.id, p.waybill_no, p.stage, p.holder_employee_id
                FROM parcel p
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                  AND p.stage = 'OUT_FOR_DELIVERY'
                  AND (p.pickup_event_id IS NULL OR NOT (p.holder_kind <=> 'WORKER') OR p.holder_employee_id IS NULL
                       OR NOT EXISTS (SELECT 1 FROM parcel_event e
                           WHERE e.id=p.pickup_event_id AND e.parcel_id=p.id AND BINARY e.event_type='COURIER_PICKED_UP'))
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "TRIP_CUSTODY_MISMATCH", "ERROR", rs.getString("id"), rs.getString("waybill_no"),
                rs.getString("stage") + " 包裹缺少本次领件事件或实际手持配送员（worker=" + rs.getObject("holder_employee_id")
                        + "）。"))
                .list();
        out.addAll(missingPickup);

        var danglingPickup = jdbc.sql("""
                SELECT p.id, p.waybill_no, p.stage, p.pickup_event_id
                FROM parcel p
                WHERE p.network_id = :network
                  AND (:waybill IS NULL OR p.waybill_no = :waybill)
                  AND p.pickup_event_id IS NOT NULL
                  AND (p.stage NOT IN ('OUT_FOR_DELIVERY', 'PENDING_STATION_RETURN')
                       OR NOT (p.holder_kind <=> 'WORKER'))
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "TRIP_CUSTODY_MISMATCH", "ERROR", rs.getString("id"), rs.getString("waybill_no"),
                rs.getString("stage") + " 包裹仍挂着未结束的本次领件事件（eventId=" + rs.getString("pickup_event_id") + "）。"))
                .list();
        out.addAll(danglingPickup);
    }

    private void checkAuthorizationCustodyInvariants(Map<String, Object> scope, List<Anomaly> out) {
        var rows = jdbc.sql("""
                SELECT p.id,p.waybill_no,p.stage,p.holder_kind,'STATION_TRANSFER' AS auth_kind,
                    COALESCE(i.authorization_status,'MISSING') AS auth_status
                FROM parcel p
                LEFT JOIN transfer_item i ON i.active_parcel_id=p.id AND i.network_id=p.network_id
                WHERE p.network_id=:network AND (:waybill IS NULL OR p.waybill_no=:waybill)
                  AND (
                    (p.stage IN ('IN_TRANSFER','AT_PICKUP_STATION') AND i.id IS NULL)
                    OR (i.authorization_status='ACTIVE' AND NOT COALESCE(
                        p.stage='IN_STATION' AND p.holder_kind='NETWORK' AND p.holder_unit_id=p.network_id
                          AND p.holder_employee_id IS NULL AND p.holder_station_id IS NULL,FALSE))
                    OR (i.authorization_status='USED' AND NOT COALESCE(
                        (i.received_event_id IS NULL AND p.stage='IN_TRANSFER' AND p.holder_kind='NETWORK'
                            AND p.holder_unit_id=p.network_id AND p.holder_employee_id IS NULL AND p.holder_station_id IS NULL)
                        OR (i.received_event_id IS NOT NULL AND p.stage='AT_PICKUP_STATION' AND p.holder_kind='PICKUP_STATION'
                            AND p.holder_station_id=i.target_station_id AND p.holder_unit_id IS NULL
                            AND p.holder_employee_id IS NULL),FALSE)))
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs, i) -> new Anomaly(
                "AUTHORIZATION_CUSTODY_MISMATCH", "ERROR", rs.getString("id"), rs.getString("waybill_no"),
                "驿站交接授权（kind=" + rs.getString("auth_kind") + "）与当前包裹状态冲突（stage="
                        + rs.getString("stage") + ", authorization_status=" + rs.getString("auth_status")
                        + ", holder=" + rs.getString("holder_kind") + "）。"))
                .list();
        out.addAll(rows);
    }

    private void checkTaskProjectionInvariants(Map<String, Object> scope, List<Anomaly> out) {
        var rows = jdbc.sql("""
                SELECT p.id,p.waybill_no,p.active_task_event_id
                FROM parcel p LEFT JOIN parcel_event t ON t.id=p.active_task_event_id AND t.parcel_id=p.id
                WHERE p.network_id=:network AND (:waybill IS NULL OR p.waybill_no=:waybill)
                  AND p.active_task_event_id IS NOT NULL
                  AND (t.id IS NULL OR NOT (t.task_network_id <=> p.network_id
                    AND t.task_revision <=> p.task_revision
                    AND BINARY t.task_method <=> BINARY p.task_method
                    AND BINARY t.task_home_address <=> BINARY p.task_home_address
                    AND t.task_station_id <=> p.task_station_id
                    AND t.task_target_area_id <=> p.task_target_area_id
                    AND BINARY t.task_source <=> BINARY p.task_source
                    AND t.task_confirmed_employee_id <=> p.task_confirmed_employee_id
                    AND t.task_confirmed_at <=> p.task_confirmed_at
                    AND BINARY t.task_consent_reference <=> BINARY p.task_consent_reference
                    AND t.task_superseded_at IS NULL))
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs,i)->new Anomaly(
                "TASK_PROJECTION_MISMATCH","ERROR",rs.getString("id"),rs.getString("waybill_no"),
                "当前投递任务与对应历史版次快照不一致，taskEventId="+rs.getString("active_task_event_id"))).list();
        out.addAll(rows);
    }

    private void checkReadyProjectionInvariants(Map<String, Object> scope, List<Anomaly> out) {
        var rows=jdbc.sql("""
                SELECT p.id,p.waybill_no,i.ready_action_id
                FROM parcel p JOIN transfer_item i ON i.parcel_id=p.id AND i.network_id=p.network_id
                LEFT JOIN delivery_action r ON r.id=i.ready_action_id AND r.parcel_id=p.id
                    AND r.network_id=p.network_id AND r.actual_station_id=i.target_station_id
                    AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKUP_READY'
                WHERE p.network_id=:network AND (:waybill IS NULL OR p.waybill_no=:waybill)
                  AND i.ready_action_id IS NOT NULL
                  AND (r.id IS NULL OR NOT (BINARY i.ready_code <=> BINARY r.pickup_code
                    AND i.code_expires_at <=> r.code_expires_at))
                ORDER BY p.id DESC LIMIT :limit
                """).params(scope).query((rs,i)->new Anomaly(
                "PICKUP_READY_PROJECTION_MISMATCH","ERROR",rs.getString("id"),rs.getString("waybill_no"),
                "驿站可取投影和原可取动作的取件码或有效期不一致，readyActionId="+rs.getString("ready_action_id"))).list();
        out.addAll(rows);
    }

    private static ApiProblems.Failure invalid() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查一致性巡检参数。");
    }

    public record Anomaly(String code, String severity, String parcelId, String waybillNo, String detail) {}

    public record AuditReport(String networkId, String waybillNo, long checkedParcels,
                              int errorCount, int pendingAsyncCount, boolean healthy,
                              OffsetDateTime checkedAt, List<Anomaly> anomalies) {}
}

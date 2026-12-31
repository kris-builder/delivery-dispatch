package org.example.delivery.fulfillment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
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

@Service
class ParcelTrace {
    private static final String EVENT_UNIT_SCOPE = """
            (e.actor_unit_id=:unit OR EXISTS (
                SELECT 1 FROM org_unit station WHERE station.id=e.actor_unit_id
                    AND station.parent_id=:unit AND station.kind='PICKUP_STATION'
            )) AND e.occurred_at IS NOT NULL AND e.event_type<>'AUTHORIZATION_SNAPSHOT_MIGRATED'
            """;

    private final JdbcClient jdbc;

    ParcelTrace(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result find(EmployeePrincipal employee, long parcelId) {
        InboundBatches.requireNetworkStaff(employee, false);
        var scope = Map.of("parcel", parcelId, "unit", employee.unitId());
        var holder = jdbc.sql("""
                SELECT p.holder_kind AS kind, u.id AS unit_id, w.legacy_worker_id AS worker_id,
                       w.legacy_worker_kind AS worker_kind, COALESCE(CAST(pt.legacy_point_id AS CHAR),CONCAT('station:',pt.id)) AS point_id
                FROM parcel p
                LEFT JOIN org_unit u ON p.holder_kind='NETWORK' AND u.id=p.holder_unit_id AND u.id=p.network_id
                LEFT JOIN employee w ON p.holder_kind='WORKER' AND w.id=p.holder_employee_id AND w.unit_id=p.network_id
                LEFT JOIN org_unit pt ON p.holder_kind='PICKUP_STATION'
                    AND pt.id=p.holder_station_id AND pt.parent_id=p.network_id AND pt.kind='PICKUP_STATION'
                WHERE p.id=:parcel AND p.network_id=:unit
                """).params(scope).query((row, index) -> party(row, "")).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "PARCEL_NOT_FOUND", "本网点查不到该运单。"));

        return new Result(Long.toString(parcelId), holder, authorization(scope), handovers(scope),
                failures(scope), exceptions(scope));
    }

    private Authorization authorization(Map<String, Long> scope) {
        return jdbc.sql("""
                SELECT 'STATION_TRANSFER' AS kind, i.authorization_status AS status,
                       NULL AS worker_id,NULL AS worker_kind,station.id AS target_unit_id,
                       CASE WHEN p.stage='AT_PICKUP_STATION' THEN COALESCE(CAST(pt.legacy_point_id AS CHAR),CONCAT('station:',pt.id)) END AS point_id,
                       i.earliest_pickup_date
                FROM transfer_item i JOIN parcel p ON p.id=i.active_parcel_id AND p.network_id=i.network_id
                JOIN org_unit station ON station.id=i.target_station_id AND station.parent_id=p.network_id
                    AND station.kind='PICKUP_STATION'
                LEFT JOIN org_unit pt ON pt.id=p.holder_station_id AND pt.parent_id=p.network_id AND pt.kind='PICKUP_STATION'
                    AND pt.id=station.id
                WHERE i.parcel_id=:parcel AND i.network_id=:unit AND (
                        (i.authorization_status='ACTIVE' AND (i.valid_until IS NULL OR i.valid_until > :now)
                            AND p.stage='IN_STATION' AND p.holder_kind='NETWORK' AND p.holder_unit_id=p.network_id)
                        OR (i.authorization_status='USED' AND p.stage='IN_TRANSFER'
                            AND p.holder_kind='NETWORK' AND p.holder_unit_id=p.network_id)
                        OR (i.authorization_status='USED' AND p.stage='AT_PICKUP_STATION'
                            AND p.holder_kind='PICKUP_STATION' AND pt.id IS NOT NULL AND EXISTS (
                                SELECT 1 FROM custody_handover h WHERE h.event_id=i.received_event_id
                                  AND h.to_kind='PICKUP_STATION' AND h.to_station_id=pt.id
                            ))
                  )
                """).params(scope).param("now", BeijingTime.now())
                .query((row, index) -> {
                    String pointId = row.getString("point_id");
                    var earliest = row.getObject("earliest_pickup_date", java.time.LocalDate.class);
                    return new Authorization(row.getString("kind"), row.getString("status"),
                            pointId == null ? row.getString("worker_id") : null,
                            pointId == null ? row.getString("worker_kind") : null,
                            row.getString("target_unit_id"), pointId,
                            earliest == null ? null : earliest.toString());
                }).optional().orElse(null);
    }

    private List<Handover> handovers(Map<String, Long> scope) {
        return jdbc.sql("""
                SELECT e.id, e.event_type, e.occurred_at, h.from_kind, h.to_kind,
                       fu.id AS from_unit_id, fw.legacy_worker_id AS from_worker_id, fw.legacy_worker_kind AS from_worker_kind,
                       COALESCE(CAST(fp.legacy_point_id AS CHAR),CONCAT('station:',fp.id)) AS from_point_id, tu.id AS to_unit_id, tw.legacy_worker_id AS to_worker_id,
                       tw.legacy_worker_kind AS to_worker_kind, COALESCE(CAST(tp.legacy_point_id AS CHAR),CONCAT('station:',tp.id)) AS to_point_id
                FROM parcel_event e JOIN custody_handover h ON h.event_id=e.id
                LEFT JOIN org_unit fu ON h.from_kind='NETWORK' AND fu.id=h.from_unit_id AND
                    (fu.id=:unit OR (fu.parent_id=:unit AND fu.kind='PICKUP_STATION'))
                LEFT JOIN org_unit tu ON h.to_kind='NETWORK' AND tu.id=h.to_unit_id AND
                    (tu.id=:unit OR (tu.parent_id=:unit AND tu.kind='PICKUP_STATION'))
                LEFT JOIN employee fw ON h.from_kind='WORKER' AND fw.id=h.from_employee_id AND fw.unit_id=:unit
                LEFT JOIN employee tw ON h.to_kind='WORKER' AND tw.id=h.to_employee_id AND tw.unit_id=:unit
                LEFT JOIN org_unit fp ON h.from_kind='PICKUP_STATION' AND fp.id=h.from_station_id AND fp.parent_id=:unit AND fp.kind='PICKUP_STATION'
                LEFT JOIN org_unit tp ON h.to_kind='PICKUP_STATION' AND tp.id=h.to_station_id AND tp.parent_id=:unit AND tp.kind='PICKUP_STATION'
                WHERE e.parcel_id=:parcel AND
                """ + EVENT_UNIT_SCOPE + """
                ORDER BY e.occurred_at, e.id
                """).params(scope).query((row, index) -> new Handover(row.getString("id"),
                        row.getString("event_type"), time(row, "occurred_at"),
                        party(row, "from_"), party(row, "to_"))).list();
    }

    private List<Failure> failures(Map<String, Long> scope) {
        return jdbc.sql("""
                SELECT a.id, a.attempt_no, a.occurred_at AS attempted_at,
                       CASE WHEN a.reason_code IN ('RECIPIENT_UNREACHABLE', 'ACCESS_BLOCKED', 'RECIPIENT_REFUSED',
                                                   'WRONG_PHONE', 'WRONG_ADDRESS', 'RECIPIENT_REQUESTED_STATION')
                            THEN a.reason_code END AS reason_code
                FROM delivery_action a
                JOIN parcel_event e ON e.id=a.event_id AND e.parcel_id=a.parcel_id
                WHERE a.parcel_id=:parcel AND a.row_kind='ATTEMPT' AND a.action_kind='FAILED' AND
                """ + EVENT_UNIT_SCOPE + """
                ORDER BY a.occurred_at, a.id
                """).params(scope).query((row, index) -> new Failure(row.getString("id"),
                        row.getInt("attempt_no"), time(row, "attempted_at"), row.getString("reason_code"))).list();
    }

    private List<ExceptionCase> exceptions(Map<String, Long> scope) {
        var actions = new HashMap<String, List<ExceptionAction>>();
        jdbc.sql("""
                SELECT a.id, a.issue_id AS exception_id, a.action_type, a.acted_at
                FROM issue_case x JOIN issue_action a ON a.issue_id=x.id AND a.network_id=x.network_id
                WHERE x.reported_parcel_id=:parcel AND x.network_id=:unit AND x.category<>'INBOUND'
                ORDER BY a.issue_id, a.acted_at, a.id
                """).params(scope).query(row -> {
                    actions.computeIfAbsent(row.getString("exception_id"), ignored -> new ArrayList<>())
                            .add(new ExceptionAction(row.getString("id"), row.getString("action_type"), time(row, "acted_at")));
                });
        return jdbc.sql("""
                SELECT x.id, x.kind, x.status, x.discovered_at, ru.id AS responsible_unit_id,
                       rw.legacy_worker_id AS responsible_worker_id, rw.legacy_worker_kind AS responsible_worker_kind, hu.id AS handling_unit_id
                FROM issue_case x
                LEFT JOIN org_unit ru ON ru.id=x.responsible_unit_id AND
                    (ru.id=:unit OR (ru.parent_id=:unit AND ru.kind='PICKUP_STATION'))
                LEFT JOIN org_unit hu ON hu.id=x.handling_unit_id AND
                    (hu.id=:unit OR (hu.parent_id=:unit AND hu.kind='PICKUP_STATION'))
                LEFT JOIN employee rw ON rw.id=x.responsible_employee_id AND rw.unit_id=:unit
                WHERE x.reported_parcel_id=:parcel AND x.network_id=:unit AND x.category<>'INBOUND'
                ORDER BY x.discovered_at, x.id
                """).params(scope).query((row, index) -> new ExceptionCase(row.getString("id"),
                        row.getString("kind"), row.getString("status"), time(row, "discovered_at"),
                        row.getString("responsible_unit_id"), row.getString("responsible_worker_id"),
                        row.getString("responsible_worker_kind"), row.getString("handling_unit_id"),
                        actions.getOrDefault(row.getString("id"), List.of()))).list();
    }

    private static Party party(ResultSet row, String prefix) throws SQLException {
        return new Party(row.getString(prefix + "kind"), row.getString(prefix + "unit_id"),
                row.getString(prefix + "worker_id"), row.getString(prefix + "worker_kind"),
                row.getString(prefix + "point_id"));
    }

    private static OffsetDateTime time(ResultSet row, String column) throws SQLException {
        return BeijingTime.fromDatabase(row.getObject(column, LocalDateTime.class));
    }

    record Result(String parcelId, Party currentHolder, Authorization authorization, List<Handover> handovers,
                  List<Failure> failedAttempts, List<ExceptionCase> exceptions) {}
    record Party(String kind, String unitId, String workerId, String workerKind, String pointId) {}
    record Authorization(String kind, String status, String workerId, String workerKind, String targetUnitId,
                         String pointId, String earliestPickupDate) {}
    record Handover(String eventId, String eventType, OffsetDateTime occurredAt, Party from, Party to) {}
    record Failure(String id, int attemptNo, OffsetDateTime attemptedAt, String reasonCode) {}
    record ExceptionCase(String id, String kind, String status, OffsetDateTime discoveredAt, String responsibleUnitId,
                         String responsibleWorkerId, String responsibleWorkerKind, String handlingUnitId,
                         List<ExceptionAction> actions) {}
    record ExceptionAction(String id, String actionType, OffsetDateTime actedAt) {}
}

package org.example.delivery.fulfillment;

import java.time.LocalDateTime;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class HomePickupAuthorizations {
    static final String CURRENT_AUTO_AUTHORIZATION = """
            pa.auto_operation_id IS NOT NULL AND pa.status = 'ACTIVE'
            AND pa.valid_until > :now
            AND EXISTS (
                SELECT 1 FROM shift_member m JOIN worker_profile w ON w.id = m.worker_id
                WHERE m.shift_id = pa.shift_id AND m.worker_id = pa.authorized_worker_id
                    AND m.duty_status = 'ON_DUTY' AND w.active
            )
            """;
    private final JdbcClient jdbc;
    private final HomeStagingCandidates candidates;
    private final InboundReceipts events;
    private final ObjectMapper json;
    private final ExternalIntercepts intercepts;

    HomePickupAuthorizations(JdbcClient jdbc, HomeStagingCandidates candidates,
                             InboundReceipts events, ObjectMapper json, ExternalIntercepts intercepts) {
        this.jdbc = jdbc;
        this.candidates = candidates;
        this.events = events;
        this.json = json;
        this.intercepts = intercepts;
    }

    public void requireAvailable(long unit, long batch, long parcel, String waybill, Snapshot snapshot) {
        // A primary-key locking read per parcel gives all overlapping releases the same lock order.
        var version = jdbc.sql("SELECT version FROM parcel WHERE id = :id AND network_id = :unit FOR UPDATE")
                .param("id", parcel).param("unit", unit).query(Long.class).optional();
        if (version.isEmpty() || version.get() != snapshot.parcelVersion()) {
            throw conflict(waybill, "包裹版本已变化。");
        }
        if (intercepts.hasOpenIntercept(parcel)) {
            throw conflict(waybill, "有外部拦截待处理。");
        }
        if (jdbc.sql("""
                SELECT pa.parcel_id FROM parcel_authorization pa
                WHERE pa.parcel_id = :parcel AND pa.status <> 'REVOKED'
                    AND (pa.auto_operation_id IS NULL OR pa.status <> 'ACTIVE' OR (
                """ + CURRENT_AUTO_AUTHORIZATION + ")) FOR UPDATE OF pa")
                .param("parcel", parcel).param("now", BeijingTime.now()).query(Long.class).optional().isPresent()) {
            throw conflict(waybill, "已有领件授权。");
        }
        var candidate = candidates.lockConfirmed(unit, batch, parcel)
                .orElseThrow(() -> conflict(waybill, "已不符合本网点当前批次的上门备货条件。"));
        if (!snapshot.agreementId().equals(candidate.agreement().id())
                || !snapshot.agreementVersion().equals(candidate.agreement().version())
                || !snapshot.areaId().equals(candidate.area().id())) {
            throw conflict(waybill, "配送约定或片区已变化，请重新生成草案。");
        }
    }

    public long authorize(EmployeePrincipal employee, long parcel, long worker, long shift, long release,
                           long operation, LocalDateTime now, LocalDateTime validUntil) {
        return authorize(employee, parcel, worker, shift, release, operation, now, validUntil, false);
    }

    void authorizeRegularCourier(EmployeePrincipal employee, long batch, long parcel, long operation, LocalDateTime now) {
        // The caller holds the parcel lock. Check the authorization before locking read dependencies.
        if (jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id = :parcel FOR UPDATE")
                .param("parcel", parcel).query(String.class).optional().filter(s -> !"REVOKED".equals(s)).isPresent()) {
            return;
        }
        long unit = employee.unitId();
        var candidate = candidates.lockConfirmed(unit, batch, parcel);
        if (candidate.isEmpty() || intercepts.hasOpenIntercept(parcel)) return;
        var worker = jdbc.sql("SELECT worker_id FROM area_duty WHERE area_id = :area FOR SHARE")
                .param("area", candidate.get().area().id()).query(Long.class).optional();
        if (worker.isEmpty()) return;
        long workerId = worker.get();
        if (jdbc.sql("""
                SELECT id FROM worker_profile WHERE id = :worker AND unit_id = :unit
                    AND active AND kind = 'NETWORK_COURIER' FOR UPDATE
                """).param("worker", workerId).param("unit", unit).query(Long.class).optional().isEmpty()) return;
        boolean hasUsableShift = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM shift_member m JOIN duty_shift s ON s.id=m.shift_id
                    WHERE m.worker_id=:worker AND m.duty_status='ON_DUTY'
                      AND s.unit_id=:unit AND s.service_date=:day AND s.ends_at>:now)
                """).param("worker", workerId).param("unit", unit).param("day", now.toLocalDate())
                .param("now", now)
                .query(Boolean.class).single();
        boolean onLeave = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM shift_member m JOIN duty_shift s ON s.id=m.shift_id
                    WHERE m.worker_id=:worker AND s.unit_id=:unit AND s.service_date=:day AND m.duty_status='ON_LEAVE')
                """).param("worker", workerId).param("unit", unit).param("day", now.toLocalDate())
                .query(Boolean.class).single();
        if (onLeave) return;
        if (!hasUsableShift) {
            LocalDateTime startsAt = now.toLocalDate().atStartOfDay();
            LocalDateTime endsAt = now.toLocalDate().plusDays(1).atStartOfDay();
            jdbc.sql("""
                    INSERT INTO duty_shift(unit_id,service_date,code,starts_at,ends_at)
                    VALUES (:unit,:day,'DEFAULT',:start,:end) ON DUPLICATE KEY UPDATE id=duty_shift.id
                    """).param("unit", unit).param("day", now.toLocalDate()).param("start", startsAt).param("end", endsAt).update();
            long defaultShift = jdbc.sql("""
                    SELECT id FROM duty_shift WHERE unit_id=:unit AND service_date=:day AND code='DEFAULT' FOR UPDATE
                    """).param("unit", unit).param("day", now.toLocalDate()).query(Long.class).single();
            jdbc.sql("""
                    INSERT INTO shift_member(shift_id,worker_id,duty_status)
                    VALUES (:shift,:worker,'ON_DUTY') ON DUPLICATE KEY UPDATE worker_id=shift_member.worker_id
                    """).param("shift", defaultShift).param("worker", workerId).update();
        }
        var shift = jdbc.sql("""
                SELECT s.id, s.ends_at FROM duty_shift s
                JOIN shift_member m ON m.shift_id = s.id AND m.worker_id = :worker AND m.duty_status = 'ON_DUTY'
                WHERE s.unit_id = :unit AND s.service_date = :day AND s.ends_at > :now
                ORDER BY s.starts_at, s.ends_at, s.id LIMIT 1 FOR SHARE OF s, m
                """).param("worker", workerId).param("unit", unit).param("day", now.toLocalDate()).param("now", now)
                .query((row, i) -> new ActiveShift(row.getLong(1), row.getObject(2, LocalDateTime.class))).optional();
        shift.filter(s -> BeijingTime.now().isBefore(s.endsAt())).ifPresent(s ->
                authorize(employee, parcel, workerId, s.id(), null, operation, now, s.endsAt(), true));
    }

    private long authorize(EmployeePrincipal employee, long parcel, long worker, long shift, Long release,
                           long operation, LocalDateTime now, LocalDateTime validUntil, boolean automatic) {
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, shift_id, release_id, auto_operation_id, valid_until)
                VALUES (:parcel, 'HOME_PICKUP', 'ACTIVE', :unit, :worker, :shift, :release, :autoOperation, :until)
                ON DUPLICATE KEY UPDATE kind = 'HOME_PICKUP', status = 'ACTIVE', unit_id = :unit,
                    authorized_worker_id = :worker, shift_id = :shift, release_id = :release, valid_until = :until,
                    auto_operation_id = :autoOperation, target_unit_id = NULL, transfer_item_id = NULL,
                    version = parcel_authorization.version + 1
                """).param("parcel", parcel).param("unit", employee.unitId()).param("worker", worker)
                .param("shift", shift).param("release", release).param("autoOperation", automatic ? operation : null)
                .param("until", validUntil).update();
        var details = json.createObjectNode()
                .put("authorizedWorkerId", Long.toString(worker))
                .put("shiftId", Long.toString(shift))
                .put("validUntil", BeijingTime.fromDatabase(validUntil).toString());
        if (automatic) details.put("autoOperationId", Long.toString(operation));
        else details.put("releaseId", Long.toString(release));
        return events.writeEvent(employee, parcel, operation, now, "HOME_PICKUP_AUTHORIZED", details);
    }

    public boolean revokeForPlan(EmployeePrincipal employee, long plan, long parcel, long operation, LocalDateTime now) {
        var authorization = jdbc.sql("""
                SELECT a.status, a.release_id
                FROM parcel_authorization a
                JOIN plan_release r ON r.id = a.release_id
                WHERE a.parcel_id = :parcel AND a.kind = 'HOME_PICKUP' AND r.plan_id = :plan
                FOR UPDATE OF a
                """).param("parcel", parcel).param("plan", plan)
                .query((row, index) -> new PlanAuthorization(row.getString(1), row.getLong(2)))
                .optional();
        boolean outOfStation = jdbc.sql("SELECT EXISTS (SELECT 1 FROM trip_parcel WHERE active_parcel_id = :parcel)")
                .param("parcel", parcel).query(Boolean.class).single();
        if (outOfStation || authorization.filter(auth -> "USED".equals(auth.status())).isPresent()) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                    "计划内已有包裹被领走，请核对实物后再处理。");
        }
        if (authorization.isEmpty() || !"ACTIVE".equals(authorization.get().status())) {
            return false;
        }
        jdbc.sql("UPDATE parcel_authorization SET status = 'REVOKED', version = version + 1 WHERE parcel_id = :parcel")
                .param("parcel", parcel).update();
        var details = json.createObjectNode().put("planId", Long.toString(plan))
                .put("releaseId", Long.toString(authorization.get().releaseId()));
        events.writeEvent(employee, parcel, operation, now, "HOME_PICKUP_REVOKED", details);
        return true;
    }

    private static ApiProblems.Failure conflict(String waybill, String reason) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "HOME_PICKUP_UNAVAILABLE", "运单 " + waybill + " " + reason);
    }

    public record Snapshot(long parcelVersion, String areaId, String agreementId, String agreementVersion) {}
    private record PlanAuthorization(String status, long releaseId) {}
    private record ActiveShift(long id, LocalDateTime endsAt) {}
}

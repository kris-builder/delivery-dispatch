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
        var candidate = candidates.lockConfirmed(unit, batch, parcel)
                .orElseThrow(() -> conflict(waybill, "已不符合本网点当前批次的上门备货条件。"));
        if (!snapshot.agreementId().equals(candidate.agreement().id())
                || !snapshot.agreementVersion().equals(candidate.agreement().version())
                || !snapshot.areaId().equals(candidate.area().id())) {
            throw conflict(waybill, "配送约定或片区已变化，请重新生成草案。");
        }
        if (jdbc.sql("SELECT parcel_id FROM parcel_authorization WHERE parcel_id = :parcel FOR UPDATE")
                .param("parcel", parcel).query(Long.class).optional().isPresent()) {
            throw conflict(waybill, "已有领件授权。");
        }
    }

    public long authorize(EmployeePrincipal employee, long parcel, long worker, long shift, long release,
                           long operation, LocalDateTime now, LocalDateTime validUntil) {
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, shift_id, release_id, valid_until)
                VALUES (:parcel, 'HOME_PICKUP', 'ACTIVE', :unit, :worker, :shift, :release, :until)
                """).param("parcel", parcel).param("unit", employee.unitId()).param("worker", worker)
                .param("shift", shift).param("release", release).param("until", validUntil).update();
        var details = json.createObjectNode()
                .put("releaseId", Long.toString(release))
                .put("authorizedWorkerId", Long.toString(worker))
                .put("shiftId", Long.toString(shift))
                .put("validUntil", BeijingTime.fromDatabase(validUntil).toString());
        return events.writeEvent(employee, parcel, operation, now, "HOME_PICKUP_AUTHORIZED", details);
    }

    private static ApiProblems.Failure conflict(String waybill, String reason) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "HOME_PICKUP_UNAVAILABLE", "运单 " + waybill + " " + reason);
    }

    public record Snapshot(long parcelVersion, String areaId, String agreementId, String agreementVersion) {}
}

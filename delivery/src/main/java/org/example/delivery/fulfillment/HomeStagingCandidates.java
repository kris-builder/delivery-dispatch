package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class HomeStagingCandidates {
    private static final String CANDIDATES = """
            SELECT p.id, p.waybill_no, p.version, area.id AS area_id, area.name AS area_name,
                   a.id AS agreement_id, a.version AS agreement_version, a.method, a.confirmed_at
            FROM inbound_receipt r
            JOIN parcel p ON p.id = r.parcel_id
            LEFT JOIN delivery_area area ON area.id = p.address_area_id AND area.network_id = :unit AND area.active
            JOIN delivery_agreement a ON a.active_parcel_id = p.id AND a.method = 'HOME'
            WHERE r.batch_id = :batch AND r.voided_at IS NULL AND p.network_id = :unit
                AND p.holder_kind = 'NETWORK' AND p.holder_unit_id = :unit AND p.stage = 'IN_STATION'
                AND NOT EXISTS (
                    SELECT 1 FROM inbound_quarantine q WHERE q.active_parcel_id = p.id
                )
            """;
    private static final String CONFIRMED_AREA = "p.pending_area_reason IS NULL AND area.id IS NOT NULL AND area.fulfillment_mode = 'DIRECT'";
    private static final RowMapper<Candidate> CANDIDATE = (row, index) -> {
        String areaId = row.getString("area_id");
        var area = areaId == null ? null : new Area(areaId, row.getString("area_name"));
        var agreement = new Agreement(row.getString("agreement_id"), row.getString("agreement_version"),
                row.getString("method"), BeijingTime.fromDatabase(row.getObject("confirmed_at", LocalDateTime.class)));
        return new Candidate(row.getLong("id"), row.getString("waybill_no"), row.getLong("version"), area, agreement);
    };
    private final InboundBatches batches;
    private final JdbcClient jdbc;

    HomeStagingCandidates(InboundBatches batches, JdbcClient jdbc) {
        this.batches = batches;
        this.jdbc = jdbc;
    }

    public List<Candidate> find(EmployeePrincipal employee, long batchId) {
        return find(employee, batchId, false);
    }

    /** Confirmed home deliveries awaiting area assignment appear as unassigned in the draft. */
    public List<Candidate> findPendingArea(EmployeePrincipal employee, long batchId) {
        return find(employee, batchId, true);
    }

    private List<Candidate> find(EmployeePrincipal employee, long batchId, boolean pendingArea) {
        InboundBatches.requireNetworkStaff(employee, false);
        long unitId = employee.unitId();
        batches.requireBatch(unitId, batchId);

        String areaFilter = pendingArea
                ? "p.pending_area_reason IS NOT NULL AND p.address_area_id IS NULL" : CONFIRMED_AREA;
        return jdbc.sql(CANDIDATES + " AND " + areaFilter
                        + " AND NOT EXISTS (SELECT 1 FROM parcel_authorization pa WHERE pa.parcel_id = p.id AND "
                        + HomePickupAuthorizations.CURRENT_AUTO_AUTHORIZATION + ") ORDER BY p.id")
                .param("batch", batchId).param("unit", unitId).param("now", BeijingTime.now()).query(CANDIDATE).list();
    }

    // The caller already holds this parcel's exclusive lock.
    Optional<Candidate> lockConfirmed(long unitId, long batchId, long parcelId) {
        return jdbc.sql(CANDIDATES + " AND " + CONFIRMED_AREA
                        + " AND p.id = :parcel FOR SHARE OF r, area, a")
                .param("batch", batchId).param("unit", unitId).param("parcel", parcelId)
                .query(CANDIDATE).optional();
    }

    public record Candidate(@JsonFormat(shape = JsonFormat.Shape.STRING) long parcelId, String waybillNo,
                            @JsonFormat(shape = JsonFormat.Shape.STRING) long parcelVersion,
                            Area area, Agreement agreement) {}

    public record Area(String id, String name) {}

    public record Agreement(String id, String version, String method, OffsetDateTime confirmedAt) {}
}

package org.example.delivery.fulfillment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 实际交付事实查询：签收时间、去向、签收类型与凭证链接。
 * 预计送达（ETA）与在途位置能力已按业务决策移除，本类只保留已提交的实际交接结果。
 */
@Service
public class DeliveryOutcomes {
    private static final String AUTHORIZED = """
            SELECT p.id, p.stage FROM parcel p
            WHERE p.id IN (:parcels) AND p.network_id = :unit
              AND (:worker IS NULL OR (p.holder_kind = 'WORKER' AND p.holder_employee_id = :worker
                AND p.pickup_event_id IS NOT NULL))
            """;
    private static final String COMPLETED = """
            SELECT r.parcel_id,r.action_kind AS kind,r.occurred_at AS completed_at,
                   COALESCE(r.legacy_proof_ref,pf.object_key) AS proof_url,
                   CASE WHEN r.action_kind='DELIVERED_TO_RECIPIENT' AND e.details->>'$.signType'=r.sign_type THEN r.sign_type END AS sign_type,
                   COALESCE(r.station_name_snapshot, r.destination_snapshot) AS destination
            FROM delivery_action r JOIN parcel_event e ON e.id=r.event_id
            LEFT JOIN delivery_proof pf ON pf.id=r.proof_id AND pf.parcel_id=r.parcel_id
            WHERE r.parcel_id IN (:parcels) AND r.row_kind='RESULT'
              AND r.action_kind IN ('DELIVERED_TO_RECIPIENT','STATION_PICKED_UP') AND NOT EXISTS (
                SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id = r.id
            )
            ORDER BY r.occurred_at DESC, r.id DESC
            """;
    private final JdbcClient jdbc;
    private final CourierPickups pickups;
    private final DeliveryProofService proofs;

    DeliveryOutcomes(JdbcClient jdbc, CourierPickups pickups, DeliveryProofService proofs) {
        this.jdbc = jdbc;
        this.pickups = pickups;
        this.proofs = proofs;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public StaffOutcome staffOutcome(EmployeePrincipal employee, long parcelId) {
        String stage = authorizedStages(employee, List.of(parcelId)).get(parcelId);
        if (stage == null) {
            throw missingParcel();
        }
        return new StaffOutcome(stage, withStaffProofLink(parcelId, actualDelivery(parcelId, stage)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, StaffOutcome> staffBatch(EmployeePrincipal employee, List<Long> parcelIds) {
        var ids = parcelIds.stream().distinct().toList();
        var stages = authorizedStages(employee, ids);
        if (stages.size() != ids.size()) {
            throw missingParcel();
        }
        var delivered = ids.stream().filter(id -> "DELIVERED".equals(stages.get(id))).toList();
        var actual = new HashMap<Long, ActualDelivery>();
        if (!delivered.isEmpty()) {
            jdbc.sql(COMPLETED).param("parcels", delivered).query(row -> {
                long id = row.getLong("parcel_id");
                if (!actual.containsKey(id)) {
                    actual.put(id, readActual(row));
                }
            });
            var proofKeys = new HashMap<Long, String>();
            actual.forEach((id, delivery) -> {
                if (delivery.proofKey() != null) {
                    proofKeys.put(id, delivery.proofKey());
                }
            });
            var downloadable = proofs.downloadableParcelIds(proofKeys);
            for (long id : downloadable) {
                actual.computeIfPresent(id, (ignored, delivery) ->
                        delivery.withProofLink("/api/v1/staff/parcels/" + id + "/proof"));
            }
        }
        var result = new LinkedHashMap<String, StaffOutcome>();
        ids.forEach(id -> result.put(id.toString(), new StaffOutcome(stages.get(id), actual.get(id))));
        return result;
    }

    private ActualDelivery withStaffProofLink(long parcelId, ActualDelivery actual) {
        if (actual == null || actual.proofKey() == null || !proofs.isDownloadable(parcelId, actual.proofKey())) {
            return actual;
        }
        return actual.withProofLink("/api/v1/staff/parcels/" + parcelId + "/proof");
    }

    private Map<Long, String> authorizedStages(EmployeePrincipal employee, List<Long> parcelIds) {
        Long worker = switch (employee.role()) {
            case "NETWORK_COURIER" -> pickups.requireNetworkCourier(employee);
            case "NETWORK_OPERATOR", "NETWORK_DISPATCHER" -> {
                if (employee.unitId() != employee.networkId()) {
                    throw forbidden();
                }
                yield null;
            }
            default -> throw forbidden();
        };
        var result = new HashMap<Long, String>();
        jdbc.sql(AUTHORIZED).param("parcels", parcelIds).param("unit", employee.unitId())
                .param("worker", worker).query(row -> {
                    result.put(row.getLong("id"), row.getString("stage"));
                });
        return result;
    }

    // Call only after authorizing the parcel, in the same read snapshot as that authorization.
    private ActualDelivery actualDelivery(long authorizedParcelId, String stage) {
        if (!"DELIVERED".equals(stage)) {
            return null;
        }
        return jdbc.sql(COMPLETED + " LIMIT 1").param("parcels", List.of(authorizedParcelId))
                .query((row, index) -> readActual(row)).optional().orElse(null);
    }

    private static ActualDelivery readActual(ResultSet row) throws SQLException {
        String proof = row.getString("proof_url");
        boolean objectKey = proof != null && !proof.startsWith("/") && !proof.startsWith("https://") && !proof.startsWith("http://");
        return new ActualDelivery(BeijingTime.fromDatabase(row.getObject("completed_at", LocalDateTime.class)),
                row.getString("kind"), row.getString("destination"), objectKey ? null : proof, row.getString("sign_type"),
                objectKey ? proof : null);
    }

    private static ApiProblems.Failure missingParcel() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可访问的运单。");
    }

    private static SecurityException forbidden() {
        return new SecurityException("Delivery outcomes require an authorized network employee");
    }

    public record StaffOutcome(String parcelStage, ActualDelivery actualDelivery) {}
    public record ActualDelivery(OffsetDateTime deliveredAt, String kind, String destination, String proofUrl, String signType,
                                 @JsonIgnore String proofKey) {
        public boolean isProofRegistered() {
            return proofKey != null;
        }

        public ActualDelivery withProofLink(String link) {
            return new ActualDelivery(deliveredAt, kind, destination, link, signType, proofKey);
        }

        public ActualDelivery(OffsetDateTime deliveredAt, String kind, String destination) {
            this(deliveredAt, kind, destination, null, null, null);
        }
    }
}
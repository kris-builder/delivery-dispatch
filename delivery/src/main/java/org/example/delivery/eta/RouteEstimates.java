package org.example.delivery.eta;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.example.delivery.fulfillment.CourierPickups;
import org.example.delivery.fulfillment.DeliveryProofService;
import org.example.delivery.fulfillment.TripPresence;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Service
public class RouteEstimates {
    private static final EstimateView UNAVAILABLE = new EstimateView(null, null, null, null, null,
            "UNAVAILABLE", null, null);
    private static final String AUTHORIZED = """
            SELECT p.id, p.stage FROM parcel p
            WHERE p.id IN (:parcels) AND p.network_id = :unit
              AND (:worker IS NULL OR (p.holder_kind = 'WORKER' AND p.holder_worker_id = :worker AND EXISTS (
                SELECT 1 FROM trip_parcel tp JOIN delivery_trip t ON t.id = tp.trip_id
                WHERE tp.active_parcel_id = p.id AND t.status = 'OPEN'
                  AND t.worker_id = :worker AND t.origin_unit_id = :unit
              )))
            """;
    private static final String COMPLETED = """
            SELECT r.parcel_id, r.kind, r.completed_at, r.proof_url,
                   CASE WHEN r.kind='DELIVERED_TO_RECIPIENT' AND e.details->>'$.signType'=r.sign_type THEN r.sign_type END AS sign_type,
                   COALESCE(r.point_name_snapshot, r.destination_snapshot) AS destination
            FROM delivery_result r JOIN parcel_event e ON e.id=r.event_id
            WHERE r.parcel_id IN (:parcels) AND NOT EXISTS (
                SELECT 1 FROM delivery_result newer WHERE newer.supersedes_result_id = r.id
            )
            ORDER BY r.completed_at DESC, r.id DESC
            """;
    private final JdbcClient jdbc;
    private final TripEta eta;
    private final CourierPickups pickups;
    private final TripPresence presence;
    private final DeliveryProofService proofs;

    RouteEstimates(JdbcClient jdbc, TripEta eta, CourierPickups pickups, TripPresence presence,
                   DeliveryProofService proofs) {
        this.jdbc = jdbc;
        this.eta = eta;
        this.pickups = pickups;
        this.presence = presence;
        this.proofs = proofs;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public StaffEstimate staffEstimate(EmployeePrincipal employee, long parcelId) {
        String stage = authorizedStages(employee, List.of(parcelId)).get(parcelId);
        if (stage == null) {
            throw missingParcel();
        }
        return new StaffEstimate(stage, estimate(parcelId, stage, true),
                withStaffProofLink(parcelId, actualDelivery(parcelId, stage)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, StaffEstimate> staffBatch(EmployeePrincipal employee, List<Long> parcelIds) {
        var ids = parcelIds.stream().distinct().toList();
        var stages = authorizedStages(employee, ids);
        if (stages.size() != ids.size()) {
            throw missingParcel();
        }
        var current = batchEstimates(ids.stream().filter(id -> "OUT_FOR_DELIVERY".equals(stages.get(id))).toList());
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
        var result = new LinkedHashMap<String, StaffEstimate>();
        ids.forEach(id -> result.put(id.toString(), new StaffEstimate(stages.get(id),
                current.getOrDefault(id, UNAVAILABLE), actual.get(id))));
        return result;
    }

    private ActualDelivery withStaffProofLink(long parcelId, ActualDelivery actual) {
        if (actual == null || actual.proofKey() == null || !proofs.isDownloadable(parcelId, actual.proofKey())) {
            return actual;
        }
        return actual.withProofLink("/api/v1/staff/parcels/" + parcelId + "/proof");
    }

    // Call after authorizing these OUT_FOR_DELIVERY parcels in the same read snapshot.
    public Map<Long, EstimateView> batchEstimates(List<Long> authorizedParcelIds) {
        if (authorizedParcelIds.isEmpty()) {
            return Map.of();
        }
        var estimates = eta.currentForAuthorizedParcels(authorizedParcelIds);
        var defaults = eta.defaultEstimates(authorizedParcelIds.stream().filter(id -> !estimates.containsKey(id)).toList());
        var result = new HashMap<Long, EstimateView>();
        authorizedParcelIds.forEach(id -> {
            var value = estimates.getOrDefault(id, defaults.get(id));
            result.put(id, value == null ? UNAVAILABLE : baseline(value, true));
        });
        return result;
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

    public EstimateView recipientEstimate(long authorizedParcelId, String stage) {
        return "OUT_FOR_DELIVERY".equals(stage) ? estimate(authorizedParcelId, stage, false) : null;
    }

    // Call only after authorizing the parcel, in the same read snapshot as that authorization.
    public ActualDelivery actualDelivery(long authorizedParcelId, String stage) {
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

    private EstimateView estimate(long parcelId, String stage, boolean staff) {
        if ("OUT_FOR_DELIVERY".equals(stage)) {
            var current = eta.currentForAuthorizedParcel(parcelId);
            if (current.isEmpty()) current = java.util.Optional.ofNullable(eta.defaultEstimates(List.of(parcelId)).get(parcelId));
            if (current.isPresent()) {
                var value = current.orElseThrow();
                if (value.from() != null && !value.basis().path("defaultOrder").asBoolean()) {
                    var road = presence.etaRoadSignal(value.networkId(), parcelId);
                    var now = BeijingTime.fromDatabase(BeijingTime.now());
                    var enhanced = EnhancedEta.predict(now, value.tripId(), value.routeVersion(),
                            value.remainingStops(), value.basis().path("lowerSecondsPerLeg").asInt(),
                            value.basis().path("upperSecondsPerLeg").asInt(), road);
                    if (enhanced != null) {
                        ObjectNode basis = null;
                        if (staff) {
                            basis = (ObjectNode) value.basis();
                            basis.putObject("enhanced").put("source", "AMAP")
                                    .put("positionCapturedAt", road.positionCapturedAt().toString())
                                    .put("roadCalculatedAt", road.calculatedAt().toString())
                                    .put("routeVersion", Long.toString(road.routeVersion()))
                                    .put("roadDurationSeconds", road.travelDurationSeconds());
                        }
                        return new EstimateView(value.remainingStops(), road.calculatedAt(),
                                Long.toString(value.routeVersion()), enhanced.from(), enhanced.until(),
                                value.status(), value.fallbackLevel(), basis);
                    }
                }
                return baseline(value, staff);
            }
        }
        return UNAVAILABLE;
    }

    private static EstimateView baseline(TripEta.Estimate value, boolean staff) {
        if (value.from() == null) {
            long legs = value.remainingStops() + 1L;
            ObjectNode basis = staff ? (ObjectNode) value.basis().deepCopy() : null;
            if (basis != null) basis.put("lowerSecondsPerLeg", 300).put("upperSecondsPerLeg", 600);
            var now = BeijingTime.fromDatabase(BeijingTime.now());
            return new EstimateView(value.remainingStops(), now, Long.toString(value.routeVersion()),
                    now.plusSeconds(300 * legs), now.plusSeconds(600 * legs),
                    "AVAILABLE", "DEFAULT", basis);
        }
        return new EstimateView(Integer.valueOf(value.remainingStops()), value.calculatedAt(),
                Long.toString(value.routeVersion()), value.from(), value.until(), value.status(),
                value.fallbackLevel(), staff ? value.basis() : null);
    }

    private static ApiProblems.Failure missingParcel() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可访问的运单。");
    }

    private static SecurityException forbidden() {
        return new SecurityException("Route estimates require an authorized network employee");
    }

    public record StaffEstimate(String parcelStage, @JsonUnwrapped EstimateView estimate, ActualDelivery actualDelivery) {}
    public record EstimateView(Integer remainingStops, OffsetDateTime calculatedAt, String routeVersion,
                               OffsetDateTime etaFrom, OffsetDateTime etaUntil, String availabilityStatus,
                               String fallbackLevel, @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode basis) {}
    public record ActualDelivery(OffsetDateTime deliveredAt, String kind, String destination, String proofUrl, String signType,
                                 @com.fasterxml.jackson.annotation.JsonIgnore String proofKey) {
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

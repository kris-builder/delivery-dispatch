package org.example.delivery.eta;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.example.delivery.fulfillment.CourierPickups;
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
    private final JdbcClient jdbc;
    private final TripEta eta;
    private final CourierPickups pickups;
    private final TripPresence presence;

    RouteEstimates(JdbcClient jdbc, TripEta eta, CourierPickups pickups, TripPresence presence) {
        this.jdbc = jdbc;
        this.eta = eta;
        this.pickups = pickups;
        this.presence = presence;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public StaffEstimate staffEstimate(EmployeePrincipal employee, long parcelId) {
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
        var stage = jdbc.sql("""
                SELECT p.stage FROM parcel p
                WHERE p.id = :parcel AND p.network_id = :unit
                  AND (:worker IS NULL OR (p.holder_kind = 'WORKER' AND p.holder_worker_id = :worker AND EXISTS (
                    SELECT 1 FROM trip_parcel tp JOIN delivery_trip t ON t.id = tp.trip_id
                    WHERE tp.active_parcel_id = p.id AND t.status = 'OPEN'
                      AND t.worker_id = :worker AND t.origin_unit_id = :unit
                  )))
                """).param("parcel", parcelId).param("unit", employee.unitId()).param("worker", worker)
                .query(String.class).optional().orElseThrow(() -> new ApiProblems.Failure(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可访问的运单。"));
        return new StaffEstimate(stage, estimate(parcelId, stage, true), actualDelivery(parcelId, stage));
    }

    public EstimateView recipientEstimate(long authorizedParcelId, String stage) {
        return "OUT_FOR_DELIVERY".equals(stage) ? estimate(authorizedParcelId, stage, false) : null;
    }

    // Call only after authorizing the parcel, in the same read snapshot as that authorization.
    public ActualDelivery actualDelivery(long authorizedParcelId, String stage) {
        if (!"DELIVERED".equals(stage)) {
            return null;
        }
        return jdbc.sql("""
                SELECT r.kind, r.completed_at, COALESCE(r.point_name_snapshot, r.destination_snapshot) AS destination
                FROM delivery_result r
                WHERE r.parcel_id = :parcel AND NOT EXISTS (
                    SELECT 1 FROM delivery_result newer WHERE newer.supersedes_result_id = r.id
                )
                ORDER BY r.completed_at DESC, r.id DESC LIMIT 1
                """).param("parcel", authorizedParcelId)
                .query((row, index) -> new ActualDelivery(
                        BeijingTime.fromDatabase(row.getObject("completed_at", LocalDateTime.class)),
                        row.getString("kind"), row.getString("destination"))).optional().orElse(null);
    }

    private EstimateView estimate(long parcelId, String stage, boolean staff) {
        if ("OUT_FOR_DELIVERY".equals(stage)) {
            var current = eta.currentForAuthorizedParcel(parcelId);
            if (current.isPresent()) {
                var value = current.orElseThrow();
                if (value.from() != null) {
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
                return new EstimateView(Integer.valueOf(value.remainingStops()), value.calculatedAt(),
                        Long.toString(value.routeVersion()), value.from(), value.until(), value.status(),
                        value.fallbackLevel(), staff ? value.basis() : null);
            }
        }
        return new EstimateView(null, null, null, null, null, "UNAVAILABLE", null, null);
    }

    private static SecurityException forbidden() {
        return new SecurityException("Route estimates require an authorized network employee");
    }

    public record StaffEstimate(String parcelStage, @JsonUnwrapped EstimateView estimate, ActualDelivery actualDelivery) {}
    public record EstimateView(Integer remainingStops, OffsetDateTime calculatedAt, String routeVersion,
                               OffsetDateTime etaFrom, OffsetDateTime etaUntil, String availabilityStatus,
                               String fallbackLevel, @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode basis) {}
    public record ActualDelivery(OffsetDateTime deliveredAt, String kind, String destination) {}
}

package org.example.delivery.eta;

import java.util.List;
import java.util.Map;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/staff")
class RouteEstimateController {
    private final TripRoutes routes;
    private final RouteEstimates estimates;

    RouteEstimateController(TripRoutes routes, RouteEstimates estimates) {
        this.routes = routes;
        this.estimates = estimates;
    }

    @GetMapping("/delivery-trips/{tripId}/stop-orders")
    TripRoutes.RouteView current(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long tripId) {
        return routes.current(employee, tripId);
    }

    @PostMapping("/delivery-trips/{tripId}/stop-orders")
    RouteVersion confirm(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long tripId,
                         @RequestBody RouteOrder order, @RequestHeader("Idempotency-Key") String key) {
        if (order.stops() == null || order.stops().isEmpty()) {
            throw invalidRoute();
        }
        var stops = order.stops().stream().map(RouteEstimateController::stop).toList();
        var result = routes.confirm(employee, tripId, decimal(order.expectedRouteVersion(), 0), stops, key);
        return new RouteVersion(Long.toString(result.routeVersion()));
    }

    @PostMapping("/delivery-trips/{tripId}/stop-orders/skips")
    RouteVersion skip(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long tripId,
                      @RequestBody StopSkip input, @RequestHeader("Idempotency-Key") String key) {
        if (input.stopNo() == null || !input.stopNo().isIntegralNumber()
                || !input.stopNo().canConvertToInt() || input.stopNo().asInt() <= 0) {
            throw invalidRoute();
        }
        var result = routes.skip(employee, tripId, decimal(input.expectedRouteVersion(), 0), input.stopNo().asInt(), key);
        return new RouteVersion(Long.toString(result.routeVersion()));
    }

    @GetMapping("/parcels/{parcelId}/route-estimate")
    RouteEstimates.StaffEstimate estimate(@AuthenticationPrincipal EmployeePrincipal employee,
                                           @PathVariable long parcelId) {
        return estimates.staffEstimate(employee, parcelId);
    }

    @PostMapping("/route-estimates:batch")
    BatchEstimates batch(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody BatchRequest input) {
        if (input.parcelIds() == null || input.parcelIds().isEmpty() || input.parcelIds().size() > 100) {
            throw invalidBatch();
        }
        List<Long> ids;
        try {
            ids = input.parcelIds().stream().map(value -> decimal(value, 1)).toList();
        } catch (ApiProblems.Failure invalid) {
            throw invalidBatch();
        }
        return new BatchEstimates(estimates.staffBatch(employee, ids));
    }

    private static ApiProblems.Failure invalidBatch() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请提供 1 至 100 个有效运单标识。");
    }

    private static TripRoutes.StopRequest stop(RouteStop input) {
        if (input == null || input.parcelIds() == null || input.displayName() == null || !input.displayName().isTextual()) {
            throw invalidRoute();
        }
        return new TripRoutes.StopRequest(input.displayName().asText(),
                input.parcelIds().stream().map(parcelId -> decimal(parcelId, 1)).toList(),
                coordinates(input.coordinates()));
    }

    private static TripRoutes.Coordinates coordinates(JsonNode input) {
        if (input == null || input.isNull()) {
            return null;
        }
        if (!input.path("longitude").isNumber() || !input.path("latitude").isNumber()) {
            throw invalidRoute();
        }
        return new TripRoutes.Coordinates(input.path("longitude").asDouble(), input.path("latitude").asDouble());
    }

    private static long decimal(JsonNode input, long minimum) {
        if (input != null && input.isTextual() && input.asText().matches("[0-9]{1,19}")) {
            try {
                long value = Long.parseLong(input.asText());
                if (value >= minimum && value < Long.MAX_VALUE) {
                    return value;
                }
            } catch (NumberFormatException ignored) {
                // Map an out-of-range decimal to the same validation error.
            }
        }
        throw invalidRoute();
    }

    private static ApiProblems.Failure invalidRoute() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_ROUTE", "请检查停靠顺序、运单标识和趟次版本。");
    }

    record BatchRequest(List<JsonNode> parcelIds) {}
    record BatchEstimates(Map<String, RouteEstimates.StaffEstimate> items) {}
    record RouteOrder(JsonNode expectedRouteVersion, List<RouteStop> stops) {}
    record RouteStop(JsonNode displayName, List<JsonNode> parcelIds, JsonNode coordinates) {}
    record StopSkip(JsonNode expectedRouteVersion, JsonNode stopNo) {}
    record RouteVersion(String routeVersion) {}
}

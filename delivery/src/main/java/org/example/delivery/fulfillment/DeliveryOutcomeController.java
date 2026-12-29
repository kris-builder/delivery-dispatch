package org.example.delivery.fulfillment;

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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/staff")
class DeliveryOutcomeController {
    private final DeliveryOutcomes outcomes;

    DeliveryOutcomeController(DeliveryOutcomes outcomes) {
        this.outcomes = outcomes;
    }

    @GetMapping("/parcels/{parcelId}/delivery-outcome")
    DeliveryOutcomes.StaffOutcome outcome(@AuthenticationPrincipal EmployeePrincipal employee,
                                          @PathVariable long parcelId) {
        return outcomes.staffOutcome(employee, parcelId);
    }

    @PostMapping("/delivery-outcomes:batch")
    BatchOutcomes batch(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody BatchRequest input) {
        if (input.parcelIds() == null || input.parcelIds().isEmpty() || input.parcelIds().size() > 100) {
            throw invalidBatch();
        }
        List<Long> ids;
        try {
            ids = input.parcelIds().stream().map(value -> decimal(value, 1)).toList();
        } catch (ApiProblems.Failure invalid) {
            throw invalidBatch();
        }
        return new BatchOutcomes(outcomes.staffBatch(employee, ids));
    }

    private static ApiProblems.Failure invalidBatch() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请提供 1 至 100 个有效运单标识。");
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
        throw invalidBatch();
    }

    record BatchRequest(List<JsonNode> parcelIds) {}
    record BatchOutcomes(Map<String, DeliveryOutcomes.StaffOutcome> items) {}
}
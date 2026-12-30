package org.example.delivery.courier;

import java.net.URI;

import org.example.delivery.fulfillment.CourierPickups;
import org.example.delivery.fulfillment.CourierDelivery;
import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
class CourierController {
    private static final URI CURRENT_WORK = URI.create("/api/v1/staff/me/current-work");
    private final CourierPickups pickups;
    private final CourierDelivery delivery;
    private final org.example.delivery.fulfillment.DeliveryProblems problems;

    CourierController(CourierPickups pickups, CourierDelivery delivery,
                      org.example.delivery.fulfillment.DeliveryProblems problems) {
        this.pickups = pickups;
        this.delivery = delivery;
        this.problems = problems;
    }

    @GetMapping("/staff/delivery-problems")
    java.util.List<org.example.delivery.fulfillment.DeliveryProblems.ProblemItem> problems(
            @AuthenticationPrincipal EmployeePrincipal employee) {
        return problems.list(employee);
    }

    @PostMapping("/staff/delivery-problems/{exceptionId}/resolve")
    org.example.delivery.fulfillment.DeliveryProblems.ResolveResult resolveProblem(
            @AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long exceptionId,
            @RequestBody ProblemResolveInput input, @RequestHeader("Idempotency-Key") String key) {
        return problems.resolve(employee, exceptionId, input.resultNote() == null ? null : input.resultNote().asText(), key);
    }

    @GetMapping("/staff/me/pickup-items")
    CourierPickups.PickupItemPage pickupItems(@AuthenticationPrincipal EmployeePrincipal employee,
                                              @RequestParam(defaultValue = "1") int page,
                                              @RequestParam(defaultValue = "20") int pageSize) {
        return pickups.pickupItems(employee, page, pageSize);
    }

    @GetMapping("/staff/me/current-work")
    CourierPickups.CurrentWorkResponse currentWork(@AuthenticationPrincipal EmployeePrincipal employee) {
        return pickups.currentWork(employee);
    }

    @PostMapping("/staff/me/pickups")
    ResponseEntity<CourierPickups.PickupResult> pickup(@AuthenticationPrincipal EmployeePrincipal employee,
                                                       @RequestBody PickupInput input,
                                                       @RequestHeader("Idempotency-Key") String key) {
        var operation = pickups.pickup(employee, input.waybillNo(), key);
        return operation.status() == 201
                ? ResponseEntity.created(CURRENT_WORK).body(operation.result())
                : ResponseEntity.ok(operation.result());
    }

    @PostMapping("/staff/me/load-returns")
    ResponseEntity<CourierPickups.LoadReturnResult> loadReturn(@AuthenticationPrincipal EmployeePrincipal employee,
                                                               @RequestBody LoadReturnInput input,
                                                               @RequestHeader("Idempotency-Key") String key) {
        var operation = pickups.loadReturn(employee, input.waybillNo(), input.reasonCode(),
                input.receivedEventId(), key);
        return ResponseEntity.status(operation.status()).body(operation.result());
    }

    @PostMapping("/staff/parcels/{parcelId}/delivery-results")
    CourierDelivery.Result deliver(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long parcelId,
                                   @RequestBody(required = false) DeliveryResultInput input,
                                   @RequestHeader("Idempotency-Key") String key) {
        return delivery.deliver(employee, parcelId, input == null ? null : input.signType(),
                input == null ? null : input.proofUrl(), key, input == null ? null : input.receivedEventId());
    }

    @PostMapping("/staff/parcels/{parcelId}/delivery-attempts")
    CourierDelivery.Result fail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long parcelId,
                                @RequestBody DeliveryAttemptInput input, @RequestHeader("Idempotency-Key") String key) {
        return delivery.fail(employee, parcelId, input.reasonCode(), key, input.receivedEventId());
    }

    @GetMapping("/operations/COURIER_PICKUP/{key}")
    CourierPickups.Operation operation(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String key) {
        return pickups.operation(employee, key);
    }

    @GetMapping("/operations/COURIER_LOAD_RETURN/{key}")
    CourierPickups.LoadReturnOperation loadReturnOperation(@AuthenticationPrincipal EmployeePrincipal employee,
                                                           @PathVariable String key) {
        return pickups.loadReturnOperation(employee, key);
    }

    record PickupInput(JsonNode waybillNo) {}
    record LoadReturnInput(JsonNode waybillNo, JsonNode reasonCode, JsonNode receivedEventId) {}
    record ProblemResolveInput(JsonNode resultNote) {}
    record DeliveryAttemptInput(JsonNode reasonCode, JsonNode receivedEventId) {}
    record DeliveryResultInput(JsonNode signType, JsonNode proofUrl, JsonNode receivedEventId) {}
}

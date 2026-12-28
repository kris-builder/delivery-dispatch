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
    private static final URI CURRENT_TRIP = URI.create("/api/v1/staff/me/delivery-trips/current");
    private final CourierPickups pickups;
    private final CourierDelivery delivery;

    CourierController(CourierPickups pickups, CourierDelivery delivery) {
        this.pickups = pickups;
        this.delivery = delivery;
    }

    @GetMapping("/staff/me/pickup-items")
    CourierPickups.PickupItemPage pickupItems(@AuthenticationPrincipal EmployeePrincipal employee,
                                              @RequestParam(defaultValue = "1") int page,
                                              @RequestParam(defaultValue = "20") int pageSize) {
        return pickups.pickupItems(employee, page, pageSize);
    }

    @GetMapping("/staff/me/delivery-trips/current")
    CourierPickups.CurrentTripResponse currentTrip(@AuthenticationPrincipal EmployeePrincipal employee) {
        return pickups.currentTrip(employee);
    }

    @PostMapping("/staff/me/pickups")
    ResponseEntity<CourierPickups.PickupResult> pickup(@AuthenticationPrincipal EmployeePrincipal employee,
                                                       @RequestBody PickupInput input,
                                                       @RequestHeader("Idempotency-Key") String key) {
        var operation = pickups.pickup(employee, input.waybillNo(), input.expectedAuthorizationVersion(), key);
        return operation.status() == 201
                ? ResponseEntity.created(CURRENT_TRIP).body(operation.result())
                : ResponseEntity.ok(operation.result());
    }

    @PostMapping("/staff/delivery-trips/{tripId}/load-returns")
    ResponseEntity<CourierPickups.LoadReturnResult> loadReturn(@AuthenticationPrincipal EmployeePrincipal employee,
                                                               @PathVariable long tripId,
                                                               @RequestBody LoadReturnInput input,
                                                               @RequestHeader("Idempotency-Key") String key) {
        var operation = pickups.loadReturn(employee, tripId, input.waybillNo(), input.reasonCode(), key);
        return ResponseEntity.status(operation.status()).body(operation.result());
    }

    @PostMapping("/staff/delivery-trips/{tripId}/closures")
    ResponseEntity<CourierPickups.TripClosureResult> closeTrip(@AuthenticationPrincipal EmployeePrincipal employee,
                                                               @PathVariable long tripId,
                                                               @RequestBody TripClosureInput input,
                                                               @RequestHeader("Idempotency-Key") String key) {
        var operation = pickups.closeTrip(employee, tripId, input.expectedVersion(), key);
        return ResponseEntity.status(operation.status()).body(operation.result());
    }

    @PostMapping("/staff/parcels/{parcelId}/delivery-results")
    CourierDelivery.Result deliver(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long parcelId,
                                   @RequestBody(required = false) DeliveryResultInput input,
                                   @RequestHeader("Idempotency-Key") String key) {
        return delivery.deliver(employee, parcelId, input == null ? null : input.signType(),
                input == null ? null : input.proofUrl(), key);
    }

    @PostMapping("/staff/parcels/{parcelId}/delivery-attempts")
    CourierDelivery.Result fail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long parcelId,
                                @RequestBody DeliveryAttemptInput input, @RequestHeader("Idempotency-Key") String key) {
        return delivery.fail(employee, parcelId, input.reasonCode(), key);
    }

    @PostMapping("/staff/parcels/{parcelId}/station-returns")
    CourierDelivery.Result receive(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long parcelId,
                                   @RequestHeader("Idempotency-Key") String key) {
        return delivery.receive(employee, parcelId, key);
    }

    @PostMapping("/staff/station-returns")
    CourierDelivery.Result scanReturn(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody WaybillInput input,
                                      @RequestHeader("Idempotency-Key") String key) {
        return delivery.scanReturn(employee, input.waybillNo(), key);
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

    @GetMapping("/operations/COURIER_TRIP_CLOSURE/{key}")
    CourierPickups.TripClosureOperation tripClosureOperation(@AuthenticationPrincipal EmployeePrincipal employee,
                                                             @PathVariable String key) {
        return pickups.tripClosureOperation(employee, key);
    }

    record PickupInput(JsonNode waybillNo, JsonNode expectedAuthorizationVersion) {}
    record LoadReturnInput(JsonNode waybillNo, JsonNode reasonCode) {}
    record WaybillInput(JsonNode waybillNo) {}
    record DeliveryAttemptInput(JsonNode reasonCode) {}
    record DeliveryResultInput(JsonNode signType, JsonNode proofUrl) {}
    record TripClosureInput(JsonNode expectedVersion) {}
}

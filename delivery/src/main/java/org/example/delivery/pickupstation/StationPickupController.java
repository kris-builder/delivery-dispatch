package org.example.delivery.pickupstation;

import org.example.delivery.fulfillment.StationPickups;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.TransferRoster;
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
@RequestMapping("/api/v1/staff/pickup-stations/{stationId}")
class StationPickupController {
    private final StationPickups pickups;

    StationPickupController(StationPickups pickups) {
        this.pickups = pickups;
    }

    @GetMapping("/inventory")
    StationPickups.Page inventory(@AuthenticationPrincipal EmployeePrincipal actor, @PathVariable String stationId,
            @RequestParam(required = false) String waybillNo, @RequestParam(required = false) String phone,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return pickups.inventory(actor, TransferRoster.number(stationId, false), waybillNo, phone, status, page, pageSize);
    }

    @PostMapping("/shelvings")
    StationPickups.Result shelve(@AuthenticationPrincipal EmployeePrincipal actor, @PathVariable String stationId,
            @RequestBody Shelving input, @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return pickups.record(actor, TransferRoster.number(stationId, false), input.waybillNo(), input.shelf(), key,
                StationPickups.Action.SHELVE);
    }

    @PostMapping("/pickup-confirmations")
    StationPickups.Result pickup(@AuthenticationPrincipal EmployeePrincipal actor, @PathVariable String stationId,
            @RequestBody Pickup input, @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return pickups.record(actor, TransferRoster.number(stationId, false), input.waybillNo(), null, key,
                StationPickups.Action.PICKUP, input.pickupCode(), Boolean.TRUE.equals(input.manualVerified()));
    }

    @PostMapping("/home-delivery-requests")
    StationPickups.Result requestHome(@AuthenticationPrincipal EmployeePrincipal actor, @PathVariable String stationId,
            @RequestBody HomeRequest input, @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return pickups.record(actor, TransferRoster.number(stationId, false), input.waybillNo(), input.reason(), key,
                StationPickups.Action.REQUEST_HOME);
    }

    record Shelving(JsonNode waybillNo, String shelf) {}
    record Pickup(JsonNode waybillNo, String pickupCode, Boolean manualVerified) {}
    record HomeRequest(JsonNode waybillNo, String reason) {}
}

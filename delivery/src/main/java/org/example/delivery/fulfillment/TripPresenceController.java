package org.example.delivery.fulfillment;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff")
class TripPresenceController {
    private final TripPresence presence;

    TripPresenceController(TripPresence presence) {
        this.presence = presence;
    }

    @PostMapping("/delivery-trips/{tripId}/positions")
    TripPresence.ReportResult report(@AuthenticationPrincipal EmployeePrincipal actor,
                                     @PathVariable long tripId, @RequestBody TripPresence.Sample sample) {
        return presence.report(actor, tripId, sample);
    }

    @GetMapping("/parcels/{parcelId}/trip-position")
    ResponseEntity<TripPresence.View> position(@AuthenticationPrincipal EmployeePrincipal actor,
                                               @PathVariable long parcelId,
                                               @RequestParam(defaultValue = "false") boolean details) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(presence.find(actor, parcelId, details));
    }

    @GetMapping("/parcels/{parcelId}/remaining-route")
    ResponseEntity<TripPresence.RouteView> route(@AuthenticationPrincipal EmployeePrincipal actor,
                                                @PathVariable long parcelId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(presence.route(actor, parcelId));
    }
}

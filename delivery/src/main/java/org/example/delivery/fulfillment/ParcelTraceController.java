package org.example.delivery.fulfillment;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ParcelTraceController {
    private final ParcelTrace trace;

    ParcelTraceController(ParcelTrace trace) {
        this.trace = trace;
    }

    @GetMapping("/api/v1/staff/parcels/{parcelId}/trace")
    ResponseEntity<ParcelTrace.Result> find(@AuthenticationPrincipal EmployeePrincipal employee,
                                            @PathVariable long parcelId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(trace.find(employee, parcelId));
    }
}

package org.example.delivery.tracking;

import org.example.delivery.identity.RecipientPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/parcels")
class RecipientTrackingController {
    private final RecipientParcels parcels;

    RecipientTrackingController(RecipientParcels parcels) {
        this.parcels = parcels;
    }

    @GetMapping
    RecipientParcels.Page list(@AuthenticationPrincipal RecipientPrincipal recipient,
                               @RequestParam(defaultValue = "1") int page,
                               @RequestParam(defaultValue = "20") int pageSize) {
        return parcels.list(recipient.normalizedPhone(), page, pageSize);
    }

    @GetMapping("/{parcelId}")
    ResponseEntity<?> detail(@AuthenticationPrincipal RecipientPrincipal recipient, @PathVariable long parcelId) {
        var parcel = parcels.detail(recipient.normalizedPhone(), parcelId);
        if (parcel.isPresent()) {
            return ResponseEntity.ok(parcel.get());
        }
        // Keep request correlation in the header so both kinds of misses have identical bodies.
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new MissingParcel("about:blank", "Not Found", 404, "未找到运单。", "RESOURCE_NOT_FOUND"));
    }

    private record MissingParcel(String type, String title, int status, String detail, String code) {}
}

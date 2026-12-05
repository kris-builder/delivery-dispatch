package org.example.delivery.tracking;

import org.example.delivery.identity.RecipientPrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RecipientTrackingController {
    private final RecipientParcels parcels;

    RecipientTrackingController(RecipientParcels parcels) {
        this.parcels = parcels;
    }

    @GetMapping("/api/v1/me/parcels")
    RecipientParcels.Page list(@AuthenticationPrincipal RecipientPrincipal recipient,
                               @RequestParam(defaultValue = "1") int page,
                               @RequestParam(defaultValue = "20") int pageSize) {
        return parcels.list(recipient.normalizedPhone(), page, pageSize);
    }

    @GetMapping("/api/v1/me/parcels/{parcelId}")
    ResponseEntity<?> detail(@AuthenticationPrincipal RecipientPrincipal recipient, @PathVariable long parcelId) {
        var parcel = parcels.detail(recipient.normalizedPhone(), parcelId);
        if (parcel.isPresent()) {
            return ResponseEntity.ok(parcel.get());
        }
        return missingParcel();
    }

    @PutMapping("/api/v1/recipient/preferences")
    ResponseEntity<?> preference(@AuthenticationPrincipal RecipientPrincipal recipient, @RequestBody Preference input) {
        if (input.parcelId() == null || !input.parcelId().matches("[1-9][0-9]{0,18}") || input.homeOnly() == null) {
            throw invalidPreference();
        }
        long parcelId;
        try {
            parcelId = Long.parseLong(input.parcelId());
        } catch (NumberFormatException failure) {
            throw invalidPreference();
        }
        return parcels.updatePreference(recipient.normalizedPhone(), parcelId, input.homeOnly())
                ? ResponseEntity.ok(input) : missingParcel();
    }

    private static ApiProblems.Failure invalidPreference() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查运单标识和收货偏好。");
    }

    private static ResponseEntity<MissingParcel> missingParcel() {
        // Keep request correlation in the header so both kinds of misses have identical bodies.
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new MissingParcel("about:blank", "Not Found", 404, "未找到运单。", "RESOURCE_NOT_FOUND"));
    }

    record Preference(String parcelId, Boolean homeOnly) {}

    private record MissingParcel(String type, String title, int status, String detail, String code) {}
}

package org.example.delivery.tracking;

import java.util.Set;

import org.example.delivery.fulfillment.DeliveryProofService;
import org.example.delivery.identity.RecipientPrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.CacheControl;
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
import tools.jackson.databind.JsonNode;

@RestController
class RecipientTrackingController {
    private static final Set<String> CONTACT_MODES = Set.of("CALL_BEFORE", "SMS_ONLY", "DO_NOT_CALL");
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

    @GetMapping("/api/v1/me/parcels/{parcelId}/proof")
    ResponseEntity<?> proof(@AuthenticationPrincipal RecipientPrincipal recipient, @PathVariable long parcelId,
                            @RequestParam(defaultValue = "false") boolean download) {
        var detail = parcels.detail(recipient.normalizedPhone(), parcelId);
        if (detail.isEmpty() || detail.get().actualDelivery() == null) {
            return missingParcel();
        }
        var resolved = parcels.resolveProof(parcelId, detail.get().actualDelivery().proofKey());
        return switch (resolved.status()) {
            case AVAILABLE -> {
                String disposition = (download || resolved.extension() == null) ? "attachment" : "inline";
                String filename = resolved.extension() == null
                        ? "delivery-proof" : "delivery-proof." + resolved.extension();
                yield ResponseEntity.ok()
                        .cacheControl(CacheControl.noStore())
                        .header("X-Content-Type-Options", "nosniff")
                        .header("Content-Security-Policy", "default-src 'none'")
                        .contentType(MediaType.parseMediaType(resolved.mediaType()))
                        .header("Content-Disposition", disposition + "; filename=\"" + filename + "\"")
                        .body(new org.springframework.core.io.FileSystemResource(resolved.file()));
            }
            case EXPIRED -> throw new ApiProblems.Failure(HttpStatus.GONE, "PROOF_EXPIRED", "签收凭证已过期失效。");
            case REVOKED -> throw new ApiProblems.Failure(HttpStatus.GONE, "PROOF_REVOKED", "签收凭证已被网点作废。");
            case MISSING -> missingParcel();
        };
    }

    @GetMapping("/api/v1/me/parcels/{parcelId}/pickup-code")
    ResponseEntity<?> pickupCode(@AuthenticationPrincipal RecipientPrincipal recipient, @PathVariable long parcelId) {
        var code = parcels.pickupCode(recipient.normalizedPhone(), parcelId);
        if (code.isEmpty()) {
            return missingParcel();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(code.get());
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
        String timeWindow = nullableText(input.timeWindow(), 64);
        String contact = nullableText(input.contactPreference(), 32);
        if (contact != null && !CONTACT_MODES.contains(contact)
                || input.leaveAtDoor() != null && !input.leaveAtDoor().isNull() && !input.leaveAtDoor().isBoolean()) {
            throw invalidPreference();
        }
        Boolean leaveAtDoor = input.leaveAtDoor() == null || input.leaveAtDoor().isNull()
                ? null : input.leaveAtDoor().asBoolean();
        var update = new RecipientParcels.PreferenceUpdate(input.homeOnly(), input.timeWindow() != null, timeWindow,
                leaveAtDoor, input.contactPreference() != null, contact);
        var saved = parcels.updatePreference(recipient.normalizedPhone(), parcelId, update);
        return saved.isPresent() ? ResponseEntity.ok(saved.get()) : missingParcel();
    }

    private static String nullableText(JsonNode value, int maxLength) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual() || value.asText().codePointCount(0, value.asText().length()) > maxLength) {
            throw invalidPreference();
        }
        return value.asText().isBlank() ? null : value.asText();
    }

    private static ApiProblems.Failure invalidPreference() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查运单标识和收货偏好。");
    }

    private static ResponseEntity<MissingParcel> missingParcel() {
        // Keep request correlation in the header so both kinds of misses have identical bodies.
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new MissingParcel("about:blank", "Not Found", 404, "未找到运单。", "RESOURCE_NOT_FOUND"));
    }

    record Preference(String parcelId, Boolean homeOnly, JsonNode timeWindow, JsonNode leaveAtDoor,
                      JsonNode contactPreference) {}

    private record MissingParcel(String type, String title, int status, String detail, String code) {}
}

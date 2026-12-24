package org.example.delivery.fulfillment;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/staff")
class DeliveryProofController {
    private final DeliveryProofService proofs;

    DeliveryProofController(DeliveryProofService proofs) {
        this.proofs = proofs;
    }

    @PostMapping(value = "/parcels/{parcelId}/proof", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    DeliveryProofService.UploadedProof upload(@AuthenticationPrincipal EmployeePrincipal employee,
                                              @PathVariable long parcelId,
                                              @RequestPart("file") MultipartFile file) {
        return proofs.upload(employee, parcelId, file);
    }

    @GetMapping("/parcels/{parcelId}/proof")
    ResponseEntity<FileSystemResource> download(@AuthenticationPrincipal EmployeePrincipal employee,
                                                @PathVariable long parcelId,
                                                @RequestParam(defaultValue = "false") boolean download) {
        var resolved = proofs.downloadForStaff(employee, parcelId);
        String disposition = (download || resolved.extension() == null) ? "attachment" : "inline";
        String filename = resolved.extension() == null ? "delivery-proof" : "delivery-proof." + resolved.extension();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'")
                .header("Content-Disposition", disposition + "; filename=\"" + filename + "\"")
                .contentType(MediaType.parseMediaType(resolved.mediaType()))
                .body(new FileSystemResource(resolved.file()));
    }

    @PostMapping("/parcels/{parcelId}/proof/revoke")
    DeliveryProofService.RevokeResult revoke(@AuthenticationPrincipal EmployeePrincipal employee,
                                             @PathVariable long parcelId) {
        return proofs.revoke(employee, parcelId);
    }

    @PostMapping("/proofs/purge-expired")
    DeliveryProofService.PurgeResult purgeExpired(@AuthenticationPrincipal EmployeePrincipal employee) {
        return proofs.purgeExpired(employee);
    }
}

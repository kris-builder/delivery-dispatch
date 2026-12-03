package org.example.delivery.pickupstation;

import java.net.URI;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.TransferRoster;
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

@RestController
@RequestMapping(TransferBatchController.PATH)
class TransferBatchController {
    static final String PATH = "/api/v1/staff/transfer-batches";
    private final TransferBatches batches;

    TransferBatchController(TransferBatches batches) {
        this.batches = batches;
    }

    @PostMapping
    ResponseEntity<TransferBatches.Batch> publish(@AuthenticationPrincipal EmployeePrincipal employee,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody TransferBatches.Input input) {
        var result = batches.publish(employee, input, key);
        return ResponseEntity.created(URI.create(PATH + "/" + result.id())).body(result);
    }

    @GetMapping("/{id}")
    TransferBatches.Batch detail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String id) {
        return batches.detail(employee, TransferRoster.number(id, false));
    }

    @GetMapping("/candidates")
    TransferBatches.Candidate candidate(@AuthenticationPrincipal EmployeePrincipal employee,
            @RequestParam String targetUnitId, @RequestParam String waybillNo) {
        return batches.candidate(employee, TransferRoster.number(targetUnitId, false), waybillNo);
    }
}

package org.example.delivery.fulfillment;

import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff")
class CourierBatchScanController {
    private final CourierBatchScans scans;

    CourierBatchScanController(CourierBatchScans scans) {
        this.scans = scans;
    }

    @GetMapping("/scan-events/receipts/{clientEventId}")
    CourierBatchScans.ReceiptLookup receipt(@AuthenticationPrincipal EmployeePrincipal employee,
                                            @PathVariable String clientEventId) {
        return scans.receipt(employee, clientEventId);
    }

    @PostMapping("/scan-events/batch-sync")
    CourierBatchScans.SyncResult sync(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody OfflineBatch input) {
        return scans.sync(employee, input.events());
    }

    @PostMapping("/delivery-signoffs/batch")
    CourierBatchScans.BatchResult signoffs(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody DeliveryBatch input) {
        return scans.deliver(employee, input.items(), false);
    }

    @PostMapping("/delivery-failures/batch")
    CourierBatchScans.BatchResult failures(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody DeliveryBatch input) {
        return scans.deliver(employee, input.items(), true);
    }

    record OfflineBatch(List<CourierBatchScans.OfflineEvent> events) {}
    record DeliveryBatch(List<CourierBatchScans.DeliveryItem> items) {}
}

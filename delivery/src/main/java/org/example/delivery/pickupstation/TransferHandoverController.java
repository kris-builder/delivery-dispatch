package org.example.delivery.pickupstation;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.TransferRoster;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff")
class TransferHandoverController {
    private final TransferHandovers handovers;

    private final TransferReturns returns;

    TransferHandoverController(TransferHandovers handovers, TransferReturns returns) {
        this.handovers = handovers;
        this.returns = returns;
    }

    @GetMapping("/transfer-driver/batches")
    TransferHandovers.Workbench workbench(@AuthenticationPrincipal EmployeePrincipal employee) {
        return handovers.workbench(employee);
    }

    @GetMapping("/transfer-batches")
    TransferHandovers.Workbench batches(@AuthenticationPrincipal EmployeePrincipal employee) {
        return handovers.staffWorkbench(employee);
    }

    @GetMapping("/transfer-driver/batches/{id}")
    TransferHandovers.View driverDetail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String id) {
        return handovers.detail(employee, TransferRoster.number(id, false), true);
    }

    @GetMapping("/transfer-batches/{id}/handover")
    TransferHandovers.View detail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String id) {
        return handovers.detail(employee, TransferRoster.number(id, false), false);
    }

    @PostMapping("/transfer-driver/batches/{id}/load-confirmations")
    TransferHandovers.Confirmation confirmLoad(@AuthenticationPrincipal EmployeePrincipal employee,
            @PathVariable String id, @RequestBody TransferHandovers.Input input,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return handovers.confirm(employee, TransferRoster.number(id, false), input, key, TransferHandovers.Phase.LOAD);
    }

    @PostMapping("/transfer-driver/batches/{id}/arrival-confirmations")
    TransferHandovers.Confirmation confirmArrival(@AuthenticationPrincipal EmployeePrincipal employee,
            @PathVariable String id, @RequestBody TransferHandovers.Input input,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return handovers.confirm(employee, TransferRoster.number(id, false), input, key, TransferHandovers.Phase.ARRIVAL);
    }

    @PostMapping("/transfer-batches/{id}/loads")
    TransferHandovers.View send(@AuthenticationPrincipal EmployeePrincipal employee,
            @PathVariable String id, @RequestBody TransferHandovers.Input input,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return handovers.commit(employee, TransferRoster.number(id, false), input, key, TransferHandovers.Phase.LOAD);
    }

    @PostMapping("/transfer-batches/{id}/receipts")
    TransferHandovers.View receive(@AuthenticationPrincipal EmployeePrincipal employee,
            @PathVariable String id, @RequestBody TransferHandovers.Input input,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return handovers.commit(employee, TransferRoster.number(id, false), input, key, TransferHandovers.Phase.ARRIVAL);
    }
    @PostMapping("/transfer-driver/batches/{id}/return-confirmations")
    TransferHandovers.View carry(@AuthenticationPrincipal EmployeePrincipal employee,
            @PathVariable String id, @RequestBody TransferReturns.Input input,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return returns.record(employee, TransferRoster.number(id, false), input, key, true);
    }

    @PostMapping("/transfer-batches/{id}/return-receipts")
    TransferHandovers.View returnReceipt(@AuthenticationPrincipal EmployeePrincipal employee,
            @PathVariable String id, @RequestBody TransferReturns.Input input,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return returns.record(employee, TransferRoster.number(id, false), input, key, false);
    }
}

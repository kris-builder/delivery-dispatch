package org.example.delivery.fulfillment;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff/consistency")
class ConsistencyAuditController {
    private final ConsistencyAuditService auditService;

    ConsistencyAuditController(ConsistencyAuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping("/audit")
    ConsistencyAuditService.AuditReport audit(@AuthenticationPrincipal EmployeePrincipal employee,
                                              @RequestParam(required = false) String waybillNo,
                                              @RequestParam(required = false) Integer limit) {
        return auditService.audit(employee, waybillNo, limit);
    }
}

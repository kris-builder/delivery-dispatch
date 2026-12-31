package org.example.delivery.fulfillment;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff/workload")
class WorkloadController {
    private final WorkloadReadModel workload;

    WorkloadController(WorkloadReadModel workload) {
        this.workload = workload;
    }

    @GetMapping
    WorkloadReadModel.Statement statement(@AuthenticationPrincipal EmployeePrincipal employee,
                                         @RequestParam(name = "businessDate", required = false) String businessDate) {
        return workload.find(employee, businessDate);
    }
}

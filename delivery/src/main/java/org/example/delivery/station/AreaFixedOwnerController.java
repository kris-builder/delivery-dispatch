package org.example.delivery.station;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff/areas/{areaId}/fixed-owner")
class AreaFixedOwnerController {
    private final AreaFixedOwners owners;

    AreaFixedOwnerController(AreaFixedOwners owners) {
        this.owners = owners;
    }

    @GetMapping
    AreaFixedOwners.Result get(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String areaId) {
        return owners.get(employee, parseId(areaId));
    }

    @PostMapping
    AreaFixedOwners.Result change(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String areaId,
            @RequestBody Input input, @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return owners.change(employee, parseId(areaId), parseId(input.workerId()), input.expectedVersion(), key);
    }

    private static long parseId(String value) {
        try {
            if (value != null && value.matches("[0-9]+")) {
                long id = Long.parseLong(value);
                if (id > 0) return id;
            }
        } catch (NumberFormatException ignored) { }
        throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查片区和配送员。");
    }

    record Input(String workerId, String expectedVersion) {}
}

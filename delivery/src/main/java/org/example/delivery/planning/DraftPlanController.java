package org.example.delivery.planning;

import java.net.URI;
import java.time.Instant;
import java.time.Duration;

import org.example.delivery.redis.DistributedLockService;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.StationQueries;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(DraftPlanController.PATH)
class DraftPlanController {
    static final String PATH = "/api/v1/staff/delivery-plans";
    private final DraftPlans drafts;
    private final DraftReleases releases;
    private final PlanRevocations revocations;
    private final DistributedLockService locks;

    DraftPlanController(DraftPlans drafts, DraftReleases releases, PlanRevocations revocations, DistributedLockService locks) {
        this.drafts = drafts;
        this.releases = releases;
        this.revocations = revocations;
        this.locks = locks;
    }

    @PostMapping
    ResponseEntity<DraftPlanStore.Detail> create(@AuthenticationPrincipal EmployeePrincipal employee,
                                               @RequestBody DraftPlans.CreateDraft input) {
        var result = drafts.create(employee, input);
        return ResponseEntity.created(URI.create(PATH + "/" + result.id())).body(result);
    }

    @GetMapping("/{id}")
    DraftPlanStore.Detail detail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long id) {
        return drafts.detail(employee, id);
    }

    @GetMapping
    java.util.List<DraftPlanStore.Summary> recent(@AuthenticationPrincipal EmployeePrincipal employee,
                                                  @RequestParam(defaultValue = "10") int limit) {
        return drafts.recent(employee, limit);
    }

    @PostMapping("/{id}/releases")
    DraftReleases.Release release(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long id,
                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                @RequestBody DraftReleases.Input input) {
        return locks.withLock("plan-publish:" + employee.unitId() + ":" + id, Duration.ofMillis(250),
                () -> releases.publish(employee, id, input, key));
    }

    @PostMapping("/{id}/revocations")
    PlanRevocations.Result revoke(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long id,
                                  @RequestHeader("Idempotency-Key") String key,
                                  @RequestBody PlanRevocations.Input input) {
        return revocations.revoke(employee, id, input, key);
    }

    @PatchMapping("/{id}")
    DraftPlanStore.Detail adjust(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long id,
                                 @RequestBody DraftPlans.AdjustDraft input) {
        return drafts.adjust(employee, id, input);
    }

    @GetMapping("/{id}/support-workers")
    StationQueries.Page<StationQueries.Worker> supportWorkers(@AuthenticationPrincipal EmployeePrincipal employee,
                                                            @PathVariable long id,
                                                            @RequestParam(defaultValue = "1") int page,
                                                            @RequestParam(defaultValue = "20") int pageSize) {
        return drafts.supportWorkers(employee, id, page, pageSize);
    }

    @GetMapping("/eligible-shifts")
    StationQueries.Page<StationQueries.Shift> eligibleShifts(@AuthenticationPrincipal EmployeePrincipal employee,
                                                          @RequestParam Instant at,
                                                          @RequestParam(defaultValue = "1") int page,
                                                          @RequestParam(defaultValue = "20") int pageSize) {
        return drafts.eligibleShifts(employee, at, page, pageSize);
    }
}

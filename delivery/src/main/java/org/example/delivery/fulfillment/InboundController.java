package org.example.delivery.fulfillment;

import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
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
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
class InboundController {
    private final InboundReceiptVoids receiptVoids;
    private final InboundBatches batches;
    private final InboundReceipts receipts;
    private final WaybillLookup waybills;
    private final AreaAssignments assignments;
    private final SortCredits sortCredits;
    private final InboundQuarantines quarantines;
    private final InboundQuarantineReviews quarantineReviews;
    private final HomeStagingCandidates homeCandidates;
    private final HomePickupReassignments reassignments;

    InboundController(InboundBatches batches, InboundReceipts receipts, WaybillLookup waybills,
                      AreaAssignments assignments, SortCredits sortCredits, InboundQuarantines quarantines,
                      InboundQuarantineReviews quarantineReviews, HomeStagingCandidates homeCandidates,
                      InboundReceiptVoids receiptVoids, HomePickupReassignments reassignments) {
        this.receiptVoids = receiptVoids;
        this.batches = batches;
        this.receipts = receipts;
        this.waybills = waybills;
        this.assignments = assignments;
        this.sortCredits = sortCredits;
        this.quarantines = quarantines;
        this.quarantineReviews = quarantineReviews;
        this.homeCandidates = homeCandidates;
        this.reassignments = reassignments;
    }

    @PostMapping("/staff/inbound-batches")
    ResponseEntity<InboundBatches.BatchDetail> importManifest(@AuthenticationPrincipal EmployeePrincipal employee,
                                                            @RequestBody InboundBatches.Manifest manifest) {
        var result = batches.importManifest(employee, manifest);
        return result.created()
                ? ResponseEntity.created(URI.create("/api/v1/staff/inbound-batches/" + result.batch().id())).body(result.batch())
                : ResponseEntity.ok(result.batch());
    }

    @GetMapping("/staff/inbound-batches")
    List<InboundBatches.BatchSummary> list(@AuthenticationPrincipal EmployeePrincipal employee) {
        return batches.list(employee);
    }

    @GetMapping("/staff/inbound-batches/locate")
    InboundBatches.BatchSummary locate(@AuthenticationPrincipal EmployeePrincipal employee,
                                       @RequestParam String waybillNo) {
        return batches.locateExpected(employee, waybillNo)
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "WAYBILL_NOT_EXPECTED",
                        "此运单不在本网点应到清单，请核对上游明细。"));
    }

    @GetMapping("/staff/inbound-batches/{batchId}")
    InboundBatches.BatchDetail detail(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long batchId) {
        return batches.detail(employee, batchId);
    }

    @GetMapping("/staff/inbound-batches/{batchId}/home-staging")
    HomeStagingDetail homeStaging(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long batchId) {
        return new HomeStagingDetail(Long.toString(batchId), homeCandidates.find(employee, batchId));
    }

    @PostMapping("/staff/inbound-batches/{batchId}/receipts")
    ResponseEntity<InboundReceipts.Receipt> scan(@AuthenticationPrincipal EmployeePrincipal employee,
                                                 @PathVariable long batchId, @RequestBody ScanInput input,
                                                 @RequestHeader("Idempotency-Key") String key) {
        JsonNode confirm = input.quarantineIfUnlisted();
        if (confirm != null && !confirm.isNull() && !confirm.isBoolean()) {
            throw InboundBatches.invalid("是否隔离清单外包裹必须为布尔值。");
        }
        var operation = receipts.scan(employee, batchId, input.waybillNo(), input.brandCode(), input.brandPayload(),
                confirm != null && confirm.asBoolean(), key, quarantines::registerFromScan);
        var result = operation.result();
        return operation.status() == 201
                ? ResponseEntity.created(URI.create("/api/v1/staff/inbound-receipts/" + result.receiptId())).body(result)
                : ResponseEntity.ok(result);
    }

    @GetMapping("/staff/inbound-receipts/{receiptId}")
    InboundReceipts.Receipt receipt(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long receiptId) {
        return receipts.receipt(employee, receiptId);
    }

    @PostMapping("/staff/inbound-receipts/{receiptId}/voids")
    InboundReceiptVoids.Result voidReceipt(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long receiptId,
                                          @RequestBody InboundReceiptVoids.Input input,
                                          @RequestHeader("Idempotency-Key") String key) {
        return receiptVoids.voidReceipt(employee, receiptId, input, key);
    }

    @PostMapping("/staff/inbound-batches/{batchId}/quarantines")
    InboundQuarantines.Quarantine registerQuarantine(@AuthenticationPrincipal EmployeePrincipal employee,
                                                     @PathVariable long batchId,
                                                     @RequestBody InboundQuarantines.Input input,
                                                     @RequestHeader("Idempotency-Key") String key) {
        return quarantines.register(employee, batchId, input, key);
    }

    @PostMapping("/staff/inbound-batches/{batchId}/quarantines/{quarantineId}/reviews")
    InboundQuarantineReviews.Review reviewQuarantine(@AuthenticationPrincipal EmployeePrincipal employee,
                                                     @PathVariable long batchId, @PathVariable long quarantineId,
                                                     @RequestBody InboundQuarantineReviews.Input input,
                                                     @RequestHeader("Idempotency-Key") String key) {
        return quarantineReviews.review(employee, batchId, quarantineId, input, key);
    }

    @GetMapping("/operations/INBOUND_RECEIPT/{key}")
    InboundReceipts.Operation operation(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable String key) {
        return receipts.operation(employee, key);
    }

    @GetMapping("/staff/parcels")
    Object lookup(@AuthenticationPrincipal EmployeePrincipal employee,
                  @RequestParam(required = false) String waybillNo, @RequestParam(required = false) String status,
                  @RequestParam(required = false) String area, @RequestParam(required = false) String q,
                  @RequestParam(required = false) String page, @RequestParam(required = false) String pageSize,
                  @RequestParam(required = false) String displayState, @RequestParam(required = false) String activity,
                  @RequestParam(required = false) String businessDate,
                  @RequestParam(required = false) String assigneeWorkerId,
                  @RequestParam(required = false) String batchId,
                  @RequestParam(required = false) WaybillLookup.Workload workload,
                  @RequestParam(required = false) String workerId,
                  @RequestParam(required = false, defaultValue = "false") boolean onLeaveUncollected) {
        String waybill = searchText(waybillNo, 64, "运单号");
        if (waybill != null && status == null && area == null && q == null && page == null && pageSize == null
                && displayState == null && activity == null && businessDate == null
                && batchId == null && workerId == null && workload == null && assigneeWorkerId == null && !onLeaveUncollected) {
            return waybills.find(employee, waybill);
        }
        Long assigneeId = optionalPositiveLong(assigneeWorkerId);
        return waybills.search(employee, waybill, searchText(status, 32, "状态"), searchText(area, 128, "片区"),
                searchText(q, 255, "关键字"), factFilter(displayState, activity, businessDate),
                assigneeId, onLeaveUncollected, optionalPositiveLong(batchId), workload,
                optionalPositiveLong(workerId), pageNumber(page, 1), pageNumber(pageSize, 20));
    }

    @PostMapping("/staff/parcels/reassignments")
    HomePickupReassignments.Result reassign(@AuthenticationPrincipal EmployeePrincipal employee,
                                            @RequestBody HomePickupReassignments.Input input,
                                            @RequestHeader("Idempotency-Key") String key) {
        return reassignments.reassign(employee, input, key);
    }

    @GetMapping("/staff/dashboard/overview")
    WaybillLookup.Overview overview(@AuthenticationPrincipal EmployeePrincipal employee) {
        return waybills.overview(employee);
    }

    private static WaybillLookup.Filter factFilter(String displayState, String activity, String businessDate) {
        try {
            var state = displayState == null ? null : WaybillLookup.DisplayState.valueOf(displayState);
            var kind = activity == null ? null : WaybillLookup.Activity.valueOf(activity);
            var date = businessDate == null ? null : LocalDate.parse(businessDate);
            if ((kind == null) == (date == null) && (date == null || date.getYear() >= 1000 && date.getYear() <= 9998)) {
                return new WaybillLookup.Filter(state, kind, date);
            }
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            // Invalid enum or date results in the same structured filter error.
        }
        throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查履约状态或发生日期。");
    }

    private static String searchText(String value, int maxLength, String label) {
        return value == null || value.isBlank() ? null : InboundBatches.requiredText(value, maxLength, label);
    }

    private static Long optionalPositiveLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value.strip());
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // fall through
        }
        throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查负责人筛选参数。");
    }

    private static int pageNumber(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException invalid) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查分页参数。");
        }
    }

    @GetMapping("/staff/parcels/pending-area")
    List<AreaAssignments.PendingParcel> pendingArea(@AuthenticationPrincipal EmployeePrincipal employee) {
        return assignments.pending(employee);
    }

    @PostMapping("/staff/parcels/{parcelId}/area-assignments")
    AreaAssignments.Assignment assignArea(@AuthenticationPrincipal EmployeePrincipal employee,
                                          @PathVariable long parcelId, @RequestBody AssignmentInput input,
                                          @RequestHeader("Idempotency-Key") String key) {
        return assignments.assign(employee, parcelId, input.areaId(), key);
    }

    @GetMapping("/staff/me/sort-credits")
    SortCredits.Statement mySortCredits(@AuthenticationPrincipal EmployeePrincipal employee,
                                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                        LocalDate date) {
        return sortCredits.findMine(employee, date);
    }

    record HomeStagingDetail(String batchId, List<HomeStagingCandidates.Candidate> candidates) {}
    record AssignmentInput(long areaId) {}
    record ScanInput(JsonNode waybillNo, JsonNode brandCode, JsonNode brandPayload, JsonNode quarantineIfUnlisted) {}
}

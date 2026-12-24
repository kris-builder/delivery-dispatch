package org.example.delivery.settlement;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.example.delivery.identity.EmployeePrincipal;
import org.springframework.format.annotation.DateTimeFormat;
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
@RequestMapping("/api/v1/staff/settlement")
class SettlementController {
    private final SettlementLedgerService ledger;
    private final SettlementReconcileService reconcile;

    SettlementController(SettlementLedgerService ledger, SettlementReconcileService reconcile) {
        this.ledger = ledger;
        this.reconcile = reconcile;
    }

    @PostMapping("/accrue")
    SettlementLedgerService.Entry accrue(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody Accrual input,
            @RequestHeader("Idempotency-Key") String key) {
        return ledger.accrueDeliveryFee(employee, input.waybillNo(), input.amount(), key);
    }

    @PostMapping("/penalties")
    SettlementLedgerService.Entry penalty(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody Penalty input,
            @RequestHeader("Idempotency-Key") String key) {
        return ledger.recordPenalty(employee, input.waybillNo(), input.workerId(), input.amount(), input.remark(), key);
    }

    @PostMapping("/appeals/{penaltyLedgerId}/approve")
    SettlementLedgerService.Entry approve(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long penaltyLedgerId,
            @RequestHeader("Idempotency-Key") String key) {
        return ledger.approveAppealReversal(employee, penaltyLedgerId, key);
    }

    @GetMapping("/ledger")
    SettlementLedgerService.Page<SettlementLedgerService.Entry> ledger(@AuthenticationPrincipal EmployeePrincipal employee,
            @RequestParam(required = false) String waybillNo,
            @RequestParam(required = false) Long workerId, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ledger.queryLedger(employee, workerId, startDate, endDate, waybillNo, page, pageSize);
    }

    @GetMapping("/summary")
    SettlementLedgerService.Summary summary(@AuthenticationPrincipal EmployeePrincipal employee,
            @RequestParam(required = false) String waybillNo,
            @RequestParam(required = false) Long workerId, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        return ledger.querySummary(employee, workerId, startDate, endDate, waybillNo);
    }

    @PostMapping("/reconcile/run")
    SettlementReconcileService.Result run(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody Reconcile input) {
        return reconcile.run(employee, input.businessDate(), input.autoCompensate(), Boolean.TRUE.equals(input.allowToday()));
    }

    @GetMapping("/reconcile/diffs")
    SettlementLedgerService.Page<SettlementReconcileService.Diff> diffs(@AuthenticationPrincipal EmployeePrincipal employee,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate businessDate, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return reconcile.diffs(employee, businessDate, page, pageSize);
    }

    record Accrual(String waybillNo, BigDecimal amount) {}
    record Penalty(String waybillNo, long workerId, BigDecimal amount, String remark) {}
    record Reconcile(LocalDate businessDate, boolean autoCompensate, Boolean allowToday) {}
}

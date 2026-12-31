package org.example.delivery.settlement;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class SettlementReconcileService {
    private final JdbcClient jdbc;
    private final SettlementLedgerService ledger;

    SettlementReconcileService(JdbcClient jdbc, SettlementLedgerService ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    public Result run(EmployeePrincipal employee, LocalDate date, boolean autoCompensate) {
        return run(employee, date, autoCompensate, false);
    }

    public Result run(EmployeePrincipal employee, LocalDate date, boolean autoCompensate, boolean allowToday) {
        return reconcile(SettlementLedgerService.dispatcher(employee), date, autoCompensate, allowToday);
    }

    Result reconcile(long network, LocalDate date, boolean autoCompensate) {
        return reconcile(network, date, autoCompensate, false);
    }

    Result reconcile(long network, LocalDate date, boolean autoCompensate, boolean allowToday) {
        LocalDate today = BeijingTime.now().toLocalDate();
        boolean validDate = date != null && date.getYear() >= 1000
                && (allowToday ? !date.isAfter(today) : date.isBefore(today));
        if (!validDate) {
            throw SettlementLedgerService.invalid();
        }
        var facts = jdbc.sql(SettlementLedgerService.DELIVERY_SOURCE + """
                 AND dr.completed_at >= :start AND dr.completed_at < :end
                 AND NOT EXISTS (
                     SELECT 1 FROM settlement_ledger l
                     WHERE l.network_id = p.network_id AND l.parcel_id = p.id AND l.waybill_no = p.waybill_no
                       AND l.beneficiary_employee_id = ch.from_employee_id
                       AND l.biz_type IN ('DELIVERY_FEE', 'RECONCILE_COMPENSATION')
                 )
                 ORDER BY p.id
                """).param("network", network).param("start", date.atStartOfDay())
                .param("end", date.plusDays(1).atStartOfDay()).query(SettlementLedgerService.Fact.class).list();
        int detected = 0;
        int compensated = 0;
        for (var fact : facts) {
            int outcome = ledger.locked(fact.waybillNo(), () -> compensate(network, date, fact, autoCompensate));
            if (outcome > 0) {
                detected++;
            }
            if (outcome == 2) {
                compensated++;
            }
        }
        return new Result(detected, compensated);
    }

    private int compensate(long network, LocalDate date, SettlementLedgerService.Fact fact, boolean autoCompensate) {
        ledger.lockParcel(network, fact.waybillNo());
        if (ledger.paid(network, fact).isPresent()) {
            return 0;
        }
        jdbc.sql("""
                INSERT INTO settlement_reconcile_diff (network_id, business_date, parcel_id, waybill_no,
                    beneficiary_employee_id, diff_type, expected_amount, actual_amount, detected_at)
                VALUES (:network, :day, :parcel, :waybill, :worker, 'MISSING_DELIVERY_FEE', :expected, 0, :now)
                ON DUPLICATE KEY UPDATE id = id
                """).param("network", network).param("day", date).param("parcel", fact.id())
                .param("waybill", fact.waybillNo()).param("worker", fact.fromEmployeeId())
                .param("expected", ledger.defaultFee).param("now", BeijingTime.now()).update();
        var open = jdbc.sql("""
                SELECT id, expected_amount FROM settlement_reconcile_diff
                WHERE network_id = :network AND business_date = :day AND waybill_no = :waybill
                  AND diff_type = 'MISSING_DELIVERY_FEE' AND status = 'OPEN'
                """).param("network", network).param("day", date).param("waybill", fact.waybillNo())
                .query((row, index) -> new OpenDiff(row.getLong("id"), row.getBigDecimal("expected_amount")))
                .optional();
        if (!autoCompensate || open.isEmpty()) {
            return 1;
        }
        var diff = open.get();
        var entry = ledger.append(network, fact.id(), fact.waybillNo(), fact.fromEmployeeId(),
                "RECONCILE_COMPENSATION", diff.expectedAmount(), date, null, fact.eventId(), null, null);
        jdbc.sql("""
                UPDATE settlement_reconcile_diff SET status = 'COMPENSATED',
                    compensated_ledger_id = :ledger, resolved_at = :now WHERE id = :id
                """).param("ledger", Long.parseLong(entry.id())).param("now", BeijingTime.now())
                .param("id", diff.id()).update();
        return 2;
    }

    public SettlementLedgerService.Page<Diff> diffs(EmployeePrincipal employee, LocalDate date, int page, int size) {
        long network = SettlementLedgerService.dispatcher(employee);
        SettlementLedgerService.checkPage(page, size);
        LocalDate day = date == null ? BeijingTime.now().toLocalDate().minusDays(1) : date;
        String filter = " FROM settlement_reconcile_diff WHERE network_id = :network AND business_date = :day";
        var items = jdbc.sql("SELECT *, (SELECT e.legacy_worker_id FROM employee e WHERE e.id=settlement_reconcile_diff.beneficiary_employee_id AND e.network_id=settlement_reconcile_diff.network_id) AS beneficiary_worker_alias" + filter + " ORDER BY id DESC LIMIT :size OFFSET :offset")
                .param("network", network).param("day", day).param("size", size).param("offset", (page - 1L) * size)
                .query((row, index) -> new Diff(SettlementLedgerService.id(row, "id"), row.getString("waybill_no"),
                        SettlementLedgerService.id(row, "beneficiary_worker_alias"), day, row.getString("diff_type"),
                        row.getBigDecimal("expected_amount").toPlainString(),
                        row.getBigDecimal("actual_amount").toPlainString(), "CNY", row.getString("status"),
                        SettlementLedgerService.id(row, "compensated_ledger_id"),
                        SettlementLedgerService.time(row, "detected_at"), SettlementLedgerService.time(row, "resolved_at")))
                .list();
        long total = jdbc.sql("SELECT COUNT(*)" + filter).param("network", network).param("day", day)
                .query(Long.class).single();
        return new SettlementLedgerService.Page<>(items, page, size, total);
    }

    private record OpenDiff(long id, java.math.BigDecimal expectedAmount) {}
    public record Result(int detected, int compensated) {}
    public record Diff(String id, String waybillNo, String accountId, LocalDate businessDate, String diffType,
            String expectedAmount, String actualAmount, String currency, String status, String compensatedLedgerId,
            OffsetDateTime detectedAt, OffsetDateTime resolvedAt) {}
}

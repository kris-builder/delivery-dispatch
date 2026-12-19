package org.example.delivery.settlement;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.redis.DistributedLockService;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class SettlementLedgerService {
    static final String DELIVERY_SOURCE = """
            SELECT p.id, p.waybill_no, ch.from_worker_id, dr.event_id, dr.completed_at
            FROM delivery_result dr
            JOIN parcel p ON p.id = dr.parcel_id
            JOIN custody_handover ch ON ch.event_id = dr.event_id
            WHERE p.network_id = :network AND dr.kind = 'DELIVERED_TO_RECIPIENT'
              AND ch.from_kind = 'WORKER' AND ch.from_worker_id IS NOT NULL
            """;

    private final JdbcClient jdbc;
    private final DistributedLockService locks;
    private final TransactionTemplate transaction;
    private final OperationReceipts operations;
    private final ObjectMapper json;
    final BigDecimal defaultFee;

    SettlementLedgerService(JdbcClient jdbc, DistributedLockService locks, PlatformTransactionManager manager,
            OperationReceipts operations, ObjectMapper json,
            @Value("${delivery.settlement.default-delivery-fee:1.50}") BigDecimal defaultFee) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.operations = operations;
        this.json = json;
        this.defaultFee = positive(defaultFee);
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Entry accrueDeliveryFee(EmployeePrincipal employee, String waybill, BigDecimal amount, String key) {
        long network = dispatcher(employee);
        BigDecimal fee = amount == null ? defaultFee : positive(amount);
        return locked(waybill, () -> {
            var receipt = reserve(employee, "SETTLEMENT_ACCRUE", key, new AccrualRequest(waybill, amount));
            long parcel = lockParcel(network, waybill);
            var fact = jdbc.sql(DELIVERY_SOURCE + " AND p.id = :parcel AND p.stage = 'DELIVERED'")
                    .param("network", network).param("parcel", parcel).query(Fact.class).optional()
                    .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                            "包裹没有可结算的配送员妥投记录。"));
            return complete(receipt, () -> paid(network, fact).orElseGet(() -> {
                var day = fact.completedAt().toLocalDate();
                var entry = append(network, parcel, waybill, fact.fromWorkerId(), "DELIVERY_FEE", fee, day,
                        null, fact.eventId(), employee.accountId(), null);
                jdbc.sql("""
                        UPDATE settlement_reconcile_diff SET status = 'IGNORED', resolved_at = :now
                        WHERE network_id = :network AND business_date = :day AND waybill_no = :waybill
                          AND diff_type = 'MISSING_DELIVERY_FEE' AND status = 'OPEN'
                        """).param("network", network).param("day", day).param("waybill", waybill)
                        .param("now", BeijingTime.now()).update();
                return entry;
            }));
        });
    }

    public void accrueDeliveredParcel(long network, long parcelId, String waybill) {
        locked(waybill, () -> {
            var found = jdbc.sql("SELECT id FROM parcel WHERE network_id=:network AND waybill_no=:waybill FOR UPDATE")
                    .param("network", network).param("waybill", waybill).query(Long.class).optional();
            if (found.isEmpty() || found.get() != parcelId) return null;
            long parcel = found.get();
            var fact = jdbc.sql(DELIVERY_SOURCE + " AND p.id = :parcel AND p.stage = 'DELIVERED'")
                    .param("network", network).param("parcel", parcel).query(Fact.class).optional();
            if (fact.isEmpty()) return null;
            var delivered = fact.get();
            paid(network, delivered).orElseGet(() -> append(network, parcel, waybill, delivered.fromWorkerId(),
                    "DELIVERY_FEE", defaultFee, delivered.completedAt().toLocalDate(), null,
                    delivered.eventId(), null, null));
            jdbc.sql("""
                    UPDATE settlement_reconcile_diff SET status='IGNORED', resolved_at=:now
                    WHERE network_id=:network AND parcel_id=:parcel AND waybill_no=:waybill
                      AND diff_type='MISSING_DELIVERY_FEE' AND status='OPEN'
                    """).param("network", network).param("parcel", parcel).param("waybill", waybill)
                    .param("now", BeijingTime.now()).update();
            return null;
        });
    }

    public Entry recordPenalty(EmployeePrincipal employee, String waybill, long worker, BigDecimal amount,
            String remark, String key) {
        long network = dispatcher(employee);
        BigDecimal deduction = positive(amount).negate();
        if (remark != null && remark.codePointCount(0, remark.length()) > 255) {
            throw invalid();
        }
        return locked(waybill, () -> {
            var receipt = reserve(employee, "SETTLEMENT_PENALTY", key, new PenaltyRequest(waybill, worker, deduction, remark));
            long parcel = lockParcel(network, waybill);
            requireWorker(network, worker);
            return complete(receipt, () -> append(network, parcel, waybill, worker, "PENALTY_DEDUCTION", deduction,
                    BeijingTime.now().toLocalDate(), null, null, employee.accountId(), remark));
        });
    }

    public Entry approveAppealReversal(EmployeePrincipal employee, long penaltyLedgerId, String key) {
        long network = dispatcher(employee);
        var penalty = jdbc.sql("""
                SELECT * FROM settlement_ledger
                WHERE network_id = :network AND id = :id AND biz_type = 'PENALTY_DEDUCTION'
                """).param("network", network).param("id", penaltyLedgerId)
                .query(SettlementLedgerService::entry).optional().orElseThrow(SettlementLedgerService::missing);
        return locked(penalty.waybillNo(), () -> {
            var receipt = reserve(employee, "SETTLEMENT_APPEAL", key, penaltyLedgerId);
            long parcel = lockParcel(network, penalty.waybillNo());
            return complete(receipt, () -> append(network, parcel, penalty.waybillNo(), Long.parseLong(penalty.accountId()),
                    "APPEAL_REVERSAL", new BigDecimal(penalty.amount()).abs(), BeijingTime.now().toLocalDate(),
                    penaltyLedgerId, null, employee.accountId(), null));
        });
    }

    private OperationReceipts.StoredOperation reserve(EmployeePrincipal employee, String action, String key, Object input) {
        OperationReceipts.requireOperationKey(key);
        return operations.reserveOperation(employee.accountId(), action, key,
                OperationReceipts.hash(json.writeValueAsBytes(List.of(employee.unitId(), input))));
    }

    private Entry complete(OperationReceipts.StoredOperation receipt, Supplier<Entry> write) {
        if (receipt.result() != null) {
            return json.readValue(receipt.result(), Entry.class);
        }
        Entry entry = write.get();
        operations.completeOperation(receipt.id(), entry, BeijingTime.now());
        return entry;
    }

    private record AccrualRequest(String waybillNo, BigDecimal amount) {}
    private record PenaltyRequest(String waybillNo, long workerId, BigDecimal amount, String remark) {}

    <T> T locked(String waybill, Supplier<T> operation) {
        if (waybill == null || waybill.isBlank() || waybill.codePointCount(0, waybill.length()) > 64) {
            throw invalid();
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Settlement lock requires a transaction-free caller");
        }
        return locks.withLock("settlement:waybill:" + waybill, Duration.ofMillis(500),
                () -> transaction.execute(status -> operation.get()));
    }

    long lockParcel(long network, String waybill) {
        // MySQL serializes writers even when the optional Redis lock is unavailable.
        return jdbc.sql("SELECT id FROM parcel WHERE network_id = :network AND waybill_no = :waybill FOR UPDATE")
                .param("network", network).param("waybill", waybill).query(Long.class).optional()
                .orElseThrow(SettlementLedgerService::missing);
    }

    java.util.Optional<Entry> paid(long network, Fact fact) {
        return jdbc.sql("""
                SELECT * FROM settlement_ledger
                WHERE network_id = :network AND parcel_id = :parcel AND account_id = :worker
                  AND waybill_no = :waybill AND biz_type IN ('DELIVERY_FEE', 'RECONCILE_COMPENSATION')
                """).param("network", network).param("parcel", fact.id()).param("worker", fact.fromWorkerId())
                .param("waybill", fact.waybillNo()).query(SettlementLedgerService::entry).optional();
    }

    Entry append(long network, long parcel, String waybill, long worker, String type, BigDecimal amount,
            LocalDate day, Long reference, Long event, Long operator, String remark) {
        var existing = jdbc.sql("""
                SELECT * FROM settlement_ledger
                WHERE network_id = :network AND parcel_id = :parcel AND waybill_no = :waybill
                  AND account_id = :worker AND biz_type = :type
                """).param("network", network).param("parcel", parcel).param("waybill", waybill)
                .param("worker", worker).param("type", type);
        var previous = existing.query(SettlementLedgerService::entry).optional();
        if (previous.isPresent()) {
            return previous.get();
        }
        try {
            jdbc.sql("""
                    INSERT INTO settlement_ledger (network_id, parcel_id, waybill_no, account_id, biz_type, amount,
                        business_date, ref_ledger_id, source_event_id, operator_account_id, remark, created_at)
                    VALUES (:network, :parcel, :waybill, :worker, :type, :amount,
                        :day, :reference, :event, :operator, :remark, :now)
                    """).param("network", network).param("parcel", parcel).param("waybill", waybill)
                    .param("worker", worker).param("type", type).param("amount", amount).param("day", day)
                    .param("reference", reference).param("event", event).param("operator", operator)
                    .param("remark", remark).param("now", BeijingTime.now()).update();
        } catch (DuplicateKeyException conflict) {
            return existing.query(SettlementLedgerService::entry).optional().orElseThrow(() ->
                    new ApiProblems.Failure(HttpStatus.CONFLICT, "SETTLEMENT_ENTRY_CONFLICT", "该结算流水已存在。"));
        }
        return existing.query(SettlementLedgerService::entry).single();
    }

    public Page<Entry> queryLedger(EmployeePrincipal employee, Long worker, LocalDate start, LocalDate end,
            int page, int pageSize) {
        return queryLedger(employee, worker, start, end, null, page, pageSize);
    }

    public Page<Entry> queryLedger(EmployeePrincipal employee, Long worker, LocalDate start, LocalDate end,
            String waybill, int page, int pageSize) {
        checkPage(page, pageSize);
        var filter = filter(employee, worker, start, end, waybill);
        var rows = selection("SELECT *", filter, " ORDER BY business_date DESC, id DESC LIMIT :size OFFSET :offset")
                .param("size", pageSize).param("offset", (page - 1L) * pageSize)
                .query(SettlementLedgerService::entry).list();
        long total = selection("SELECT COUNT(*)", filter, "").query(Long.class).single();
        return new Page<>(rows, page, pageSize, total);
    }

    public Summary querySummary(EmployeePrincipal employee, Long worker, LocalDate start, LocalDate end) {
        return querySummary(employee, worker, start, end, null);
    }

    public Summary querySummary(EmployeePrincipal employee, Long worker, LocalDate start, LocalDate end,
            String waybill) {
        var filter = filter(employee, worker, start, end, waybill);
        var totals = selection("SELECT biz_type, SUM(amount) AS amount, COUNT(*) AS entries", filter,
                " GROUP BY biz_type ORDER BY biz_type")
                .query((row, index) -> new Total(row.getString("biz_type"), row.getBigDecimal("amount").toPlainString(),
                        row.getLong("entries"))).list();
        var net = totals.stream().map(total -> new BigDecimal(total.amount()))
                .reduce(new BigDecimal("0.00"), BigDecimal::add);
        return new Summary(net.toPlainString(), "CNY", totals);
    }

    private Filter filter(EmployeePrincipal employee, Long worker, LocalDate start, LocalDate end, String waybill) {
        if (role(employee, "NETWORK_COURIER")) {
            Long self = employee.workerId();
            if (self == null || worker != null && !worker.equals(self)) {
                throw forbidden();
            }
            worker = self;
        } else {
            dispatcher(employee);
        }
        if (worker != null) {
            requireWorker(employee.unitId(), worker);
        }
        if (waybill != null && (waybill.isBlank() || waybill.codePointCount(0, waybill.length()) > 64)) {
            throw invalid();
        }
        if (waybill != null && start == null && end == null) {
            // A single parcel can have accruals and reversals on different business dates.
            return new Filter(employee.unitId(), worker, null, null, waybill);
        }
        LocalDate from = start != null ? start : end != null ? end : BeijingTime.now().toLocalDate();
        LocalDate to = end != null ? end : from;
        if (to.isBefore(from)) {
            throw invalid();
        }
        return new Filter(employee.unitId(), worker, from, to, waybill);
    }

    private JdbcClient.StatementSpec selection(String select, Filter filter, String tail) {
        var statement = jdbc.sql(select + " FROM settlement_ledger WHERE network_id = :network"
                + (filter.start() == null ? "" : " AND business_date BETWEEN :start AND :end")
                + (filter.worker() == null ? "" : " AND account_id = :worker")
                + (filter.waybill() == null ? "" : " AND waybill_no = :waybill") + tail)
                .param("network", filter.network());
        if (filter.start() != null) {
            statement.param("start", filter.start()).param("end", filter.end());
        }
        if (filter.worker() != null) {
            statement.param("worker", filter.worker());
        }
        if (filter.waybill() != null) {
            statement.param("waybill", filter.waybill());
        }
        return statement;
    }

    private void requireWorker(long network, long worker) {
        if (jdbc.sql("SELECT id FROM worker_profile WHERE id = :worker AND unit_id = :network")
                .param("worker", worker).param("network", network).query(Long.class).optional().isEmpty()) {
            throw missing();
        }
    }

    private static boolean role(EmployeePrincipal employee, String role) {
        return role.equals(employee.role());
    }

    static long dispatcher(EmployeePrincipal employee) {
        if (!role(employee, "NETWORK_DISPATCHER")) {
            throw forbidden();
        }
        return employee.unitId();
    }

    static void checkPage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw invalid();
        }
    }

    private static BigDecimal positive(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 2
                || amount.compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw invalid();
        }
        return amount.setScale(2, RoundingMode.UNNECESSARY);
    }

    static ApiProblems.Failure invalid() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "结算参数无效。");
    }

    static ApiProblems.Failure missing() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可访问的结算资源。");
    }

    private static ApiProblems.Failure forbidden() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前岗位无权执行该结算操作。");
    }

    static String id(java.sql.ResultSet row, String column) throws java.sql.SQLException {
        Long value = row.getObject(column, Long.class);
        return value == null ? null : value.toString();
    }

    static OffsetDateTime time(java.sql.ResultSet row, String column) throws java.sql.SQLException {
        LocalDateTime value = row.getObject(column, LocalDateTime.class);
        return value == null ? null : BeijingTime.fromDatabase(value);
    }

    private static Entry entry(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Entry(id(row, "id"), id(row, "parcel_id"), row.getString("waybill_no"), id(row, "account_id"),
                row.getString("biz_type"), row.getBigDecimal("amount").toPlainString(), row.getString("currency"),
                row.getObject("business_date", LocalDate.class), id(row, "ref_ledger_id"), id(row, "source_event_id"),
                id(row, "operator_account_id"), row.getString("remark"), time(row, "created_at"));
    }

    record Fact(long id, String waybillNo, long fromWorkerId, long eventId, LocalDateTime completedAt) {}
    private record Filter(long network, Long worker, LocalDate start, LocalDate end, String waybill) {}
    public record Entry(String id, String parcelId, String waybillNo, String accountId, String bizType, String amount,
            String currency, LocalDate businessDate, String refLedgerId, String sourceEventId,
            String operatorAccountId, String remark, OffsetDateTime createdAt) {}
    public record Page<T>(List<T> items, int page, int pageSize, long total) {}
    public record Total(String bizType, String amount, long entries) {}
    public record Summary(String netAmount, String currency, List<Total> totals) {}
}

package org.example.delivery;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.settlement.SettlementLedgerService;
import org.example.delivery.settlement.SettlementReconcileJob;
import org.example.delivery.settlement.SettlementReconcileService;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.redis.distributed-lock.enabled=false")
@Import(TestcontainersConfiguration.class)
class SettlementServiceTests {
    private static final String PASSWORD = "SettlementFixture123!";
    @LocalServerPort int port;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcClient jdbc;
    @Autowired OperationReceipts operations;
    @Autowired SettlementLedgerService ledger;
    @Autowired SettlementReconcileService reconcile;
    @Autowired SettlementReconcileJob job;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping mappings;

    @Test
    void concurrentAccrualReversalIsolationAndTPlusOne() throws Exception {
        LocalDate yesterday = BeijingTime.now().toLocalDate().minusDays(1);
        var dispatcher = principal(1, "NETWORK_DISPATCHER", 1, null);
        var otherNetwork = principal(2, "NETWORK_DISPATCHER", 2, null);
        var courier = principal(3, "NETWORK_COURIER", 1, 1L);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> seed(yesterday));

        concurrently(index -> {
            ledger.accrueDeliveredParcel(1, 1, "00Ab");
            return true;
        });
        var fees = ledger.queryLedger(dispatcher, 1L, yesterday, yesterday, "00Ab", 1, 20);
        assertEquals(1, fees.total());
        var fee = fees.items().getFirst();
        assertEquals("1.50", fee.amount());
        assertEquals("CNY", fee.currency());
        assertEquals("1", fee.accountId());
        assertEquals(1, count("SELECT COUNT(*) FROM settlement_ledger WHERE biz_type = 'DELIVERY_FEE' "
                + "AND beneficiary_employee_id = 3"));
        assertEquals("1", fee.sourceEventId());
        assertEquals(yesterday, fee.businessDate());
        assertEquals(1, count("SELECT COUNT(*) FROM settlement_ledger WHERE biz_type = 'DELIVERY_FEE'"));

        // A debit left by an older deployment, inserted only into this isolated test database.
        jdbc.sql("""
                INSERT INTO settlement_ledger (network_id, parcel_id, waybill_no, beneficiary_employee_id, biz_type,
                    amount, business_date, operator_employee_id, remark, created_at)
                VALUES (1, 1, '00Ab', 3, 'PENALTY_DEDUCTION', -20.00, :day, 1, 'legacy fixture', :now)
                """).param("day", BeijingTime.now().toLocalDate()).param("now", BeijingTime.now()).update();
        var penalty = ledger.queryLedger(dispatcher, 1L, null, null, "00Ab", 1, 20).items().stream()
                .filter(entry -> entry.bizType().equals("PENALTY_DEDUCTION")).findFirst().orElseThrow();
        long penaltyId = Long.parseLong(penalty.id());
        var reversals = concurrently(index -> ledger.approveAppealReversal(dispatcher, penaltyId, "s6-appeal-" + index));
        assertEquals(1, reversals.stream().map(SettlementLedgerService.Entry::id).distinct().count());
        assertEquals("20.00", reversals.getFirst().amount());
        assertEquals(penalty.id(), reversals.getFirst().refLedgerId());
        var entries = ledger.queryLedger(dispatcher, 1L, yesterday, BeijingTime.now().toLocalDate(), 1, 20);
        assertEquals(3, entries.total());
        assertTrue(entries.items().contains(penalty));
        assertEquals("1.50", ledger.querySummary(dispatcher, 1L, yesterday, BeijingTime.now().toLocalDate()).netAmount());

        assertThrows(ApiProblems.Failure.class, () -> ledger.approveAppealReversal(courier, penaltyId, "s6-appeal"));
        assertThrows(ApiProblems.Failure.class, () -> ledger.queryLedger(courier, 2L, yesterday, yesterday, 1, 20));
        assertThrows(ApiProblems.Failure.class, () -> ledger.approveAppealReversal(otherNetwork, penaltyId, "s6-appeal"));
        // Use the genuinely unbooked parcel so existing fee deduplication cannot mask either guard.
        assertEquals(0, ledger.queryLedger(dispatcher, 1L, null, null, "00ab", 1, 20).total());
        ledger.accrueDeliveredParcel(2, 2, "00ab"); // Invalid network scope.
        assertEquals(0, ledger.queryLedger(dispatcher, 1L, null, null, "00ab", 1, 20).total());
        ledger.accrueDeliveredParcel(1, 1, "00ab"); // Parcel ID must match the waybill.
        assertEquals(0, ledger.queryLedger(dispatcher, 1L, null, null, "00ab", 1, 20).total());
        assertEquals(3, count("SELECT COUNT(*) FROM settlement_ledger"));
        assertEquals(0, reconcile.run(otherNetwork, yesterday, true).detected());
        assertEquals(1, ledger.queryLedger(courier, null, yesterday, yesterday, 1, 20).total());

        assertEquals(new SettlementReconcileService.Result(1, 0), reconcile.run(dispatcher, yesterday, false));
        var open = reconcile.diffs(dispatcher, yesterday, 1, 20).items().getFirst();
        assertEquals("OPEN", open.status());
        assertEquals(3, count("SELECT COUNT(*) FROM settlement_ledger"));
        job.runTPlusOne();
        job.runTPlusOne();
        var diffs = reconcile.diffs(dispatcher, yesterday, 1, 20);
        assertEquals(1, diffs.total());
        var diff = diffs.items().getFirst();
        assertEquals(open.id(), diff.id());
        assertEquals("00ab", diff.waybillNo());
        assertEquals("COMPENSATED", diff.status());
        assertEquals("0.00", diff.actualAmount());
        assertEquals("1.50", diff.expectedAmount());
        assertEquals(1, count("SELECT COUNT(*) FROM settlement_ledger WHERE biz_type = 'RECONCILE_COMPENSATION'"));
        // The delayed automatically delivered event must not double-book a fee repaired by reconciliation.
        ledger.accrueDeliveredParcel(1, 2, "00ab");
        assertEquals(diff.compensatedLedgerId(),
                ledger.queryLedger(dispatcher, 1L, yesterday, yesterday, "00ab", 1, 20).items().getFirst().id());
        assertEquals(4, count("SELECT COUNT(*) FROM settlement_ledger"));
        verifyReadApis(penalty, reversals.getFirst(), yesterday);
    }

    private void verifyReadApis(SettlementLedgerService.Entry penalty, SettlementLedgerService.Entry reversal,
            LocalDate yesterday) throws Exception {
        String base = "/staff/settlement/";
        try (var operator = new AuthHttpClient(port); var dispatcher = new AuthHttpClient(port);
                var otherSite = new AuthHttpClient(port); var courier = new AuthHttpClient(port);
                var anonymous = new AuthHttpClient(port)) {
            expect(200, dispatcher.login("S6-1", PASSWORD));
            expect(200, otherSite.login("S6-2", PASSWORD));
            expect(200, courier.login("S6-3", PASSWORD));
            expect(200, operator.login("S6-4", PASSWORD));

            // Verify both retired paths are absent from MVC and cannot write even with a dispatcher session.
            assertTrue(mappings.getHandlerMethods().keySet().stream()
                    .flatMap(mapping -> mapping.getPatternValues().stream())
                    .noneMatch(path -> path.equals("/api/v1/staff/settlement/accrue")
                            || path.equals("/api/v1/staff/settlement/penalties")));
            int storedEntries = count("SELECT COUNT(*) FROM settlement_ledger");
            var csrf = dispatcher.csrf();
            var accrue = dispatcher.post(base + "accrue", Map.of("waybillNo", "00Ab", "amount", "99.00"),
                    csrf, "retired-accrual");
            var deduction = dispatcher.post(base + "penalties", Map.of("waybillNo", "00ab", "workerId", 1,
                    "amount", "99.00"), csrf, "retired-penalty");
            assertTrue(accrue.statusCode() >= 400 && accrue.statusCode() < 500, accrue.body());
            assertTrue(deduction.statusCode() >= 400 && deduction.statusCode() < 500, deduction.body());
            assertEquals(storedEntries, count("SELECT COUNT(*) FROM settlement_ledger"));

            var page = expect(200, dispatcher.get(base + "ledger?waybillNo=00Ab&workerId=1&pageSize=1"));
            assertEquals(3, page.path("total").asInt());
            assertEquals(1, page.path("items").size());
            var item = page.path("items").get(0);
            assertEquals(reversal.id(), item.path("id").asText());
            assertEquals(penalty.id(), item.path("refLedgerId").asText());
            assertEquals("20.00", item.path("amount").asText());
            assertTrue(item.path("amount").isString());
            assertEquals("CNY", item.path("currency").asText());

            var original = expect(200, dispatcher.get(base + "ledger?waybillNo=00Ab&page=2&pageSize=1"))
                    .path("items").get(0);
            assertEquals(penalty.id(), original.path("id").asText());
            assertEquals("-20.00", original.path("amount").asText());
            assertEquals(penalty.amount(), jdbc.sql("SELECT amount FROM settlement_ledger WHERE id = :id")
                    .param("id", Long.parseLong(penalty.id())).query(BigDecimal.class).single().toPlainString());

            var summary = expect(200, dispatcher.get(base + "summary?waybillNo=00Ab&workerId=1"));
            assertEquals("1.50", summary.path("netAmount").asText());
            assertEquals(3, summary.path("totals").size());
            assertEquals(1, expect(200, dispatcher.get(base + "ledger?waybillNo=00ab")).path("total").asInt());
            assertEquals(0, expect(200, dispatcher.get(base + "ledger?waybillNo=00AB")).path("total").asInt());
            assertEquals(1, expect(200, dispatcher.get(base + "ledger?waybillNo=00Ab&startDate=" + yesterday))
                    .path("total").asInt());
            assertEquals(2, expect(200, dispatcher.get(base + "ledger")).path("total").asInt());
            assertEquals("0.00", expect(200, dispatcher.get(base + "summary")).path("netAmount").asText());
            assertEquals(0, expect(200, otherSite.get(base + "ledger?waybillNo=00Ab")).path("total").asInt());
            assertEquals("0.00", expect(200, otherSite.get(base + "summary?waybillNo=00Ab")).path("netAmount").asText());
            assertEquals(3, expect(200, courier.get(base + "ledger?waybillNo=00Ab")).path("total").asInt());
            expect(403, courier.get(base + "summary?waybillNo=00Ab&workerId=2"));
            expect(403, courier.get(base + "summary?waybillNo=00Ab&workerId=3"));
            expect(403, operator.get(base + "ledger?waybillNo=00Ab"));
            expect(401, anonymous.get(base + "ledger?waybillNo=00Ab"));
            var diffs = expect(200, dispatcher.get(base + "reconcile/diffs?businessDate=" + yesterday + "&pageSize=1"));
            assertEquals("COMPENSATED", diffs.path("items").get(0).path("status").asText());
            assertEquals(0, expect(200, otherSite.get(base + "reconcile/diffs?businessDate=" + yesterday))
                    .path("total").asInt());
            expect(403, courier.get(base + "reconcile/diffs?businessDate=" + yesterday));
        }
    }

    private int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private void seed(LocalDate yesterday) {
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (1, 'S6-1', 'Test network', 'NETWORK', 'Asia/Shanghai'),
                       (2, 'S6-2', 'Other network', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO employee (id, network_id, unit_id, role_code, login_name, password_hash,
                                      login_status, must_change_password, session_version, legacy_account_id)
                VALUES (1, 1, 1, 'NETWORK_DISPATCHER', 'S6-1', :password, 'ACTIVE', FALSE, 0, 1),
                       (2, 2, 2, 'NETWORK_DISPATCHER', 'S6-2', :password, 'ACTIVE', FALSE, 0, 2),
                       (4, 1, 1, 'NETWORK_OPERATOR', 'S6-4', :password, 'ACTIVE', FALSE, 0, 4)
                """).param("password", passwords.encode(PASSWORD)).update();
        // Alias 1 overlaps the dispatcher employee ID; alias 2 overlaps the other network's dispatcher.
        jdbc.sql("""
                INSERT INTO employee (id, network_id, unit_id, role_code, login_name, password_hash, login_status,
                                      must_change_password, session_version, legacy_account_id, employee_no, display_name,
                                      employment_active, legacy_worker_id, legacy_worker_kind)
                VALUES (3, 1, 1, 'NETWORK_COURIER', 'S6-3', :password, 'ACTIVE', FALSE, 0, 3,
                        'S6-1', 'Courier', TRUE, 1, 'NETWORK_COURIER'),
                       (5, 1, 1, 'NETWORK_COURIER', NULL, NULL, 'NO_LOGIN', NULL, NULL, NULL,
                        'S6-2', 'Other courier', TRUE, 2, 'NETWORK_COURIER')
                """).param("password", passwords.encode(PASSWORD)).update();
        for (int id = 1; id <= 2; id++) {
            var time = id == 1 ? yesterday.atStartOfDay() : yesterday.atTime(23, 59, 59);
            jdbc.sql("""
                    INSERT INTO parcel (id, network_id, waybill_no, stage, holder_kind, created_at, updated_at)
                    VALUES (:id, 1, :waybill, 'DELIVERED', 'RECIPIENT', :time, :time)
                    """).param("id", id).param("waybill", id == 1 ? "00Ab" : "00ab").param("time", time).update();
            var receipt = operations.reserveOperation(3, "DELIVERED_TO_RECIPIENT", "settlement-fixture-" + id,
                    OperationReceipts.hash(new byte[]{(byte) id}), time);
            jdbc.sql("""
                    INSERT INTO parcel_event (id, parcel_id, event_type, actor_employee_id, actor_unit_id,
                        operation_receipt_id, occurred_at, details)
                    VALUES (:id, :id, 'DELIVERED_TO_RECIPIENT', 3, 1, :receipt, :time, JSON_OBJECT())
                    """).param("id", id).param("receipt", receipt.id()).param("time", time).update();
            jdbc.sql("""
                    INSERT INTO delivery_action (network_id, parcel_id, event_id, row_kind, action_kind, destination_snapshot, occurred_at)
                    SELECT network_id,id,:id,'RESULT','DELIVERED_TO_RECIPIENT','Test address',:time FROM parcel WHERE id=:id
                    """).param("id", id).param("time", time).update();
            jdbc.sql("""
                    INSERT INTO custody_handover (event_id, from_kind, from_employee_id, to_kind)
                    VALUES (:id, 'WORKER', 3, 'RECIPIENT')
                    """).param("id", id).update();
        }
    }

    private static EmployeePrincipal principal(long id, String role, long unit, Long worker) {
        return new EmployeePrincipal(id, role, unit, "Test network", "Asia/Shanghai", unit, worker, false, 0);
    }

    private static <T> java.util.List<T> concurrently(IntFunction<T> action) throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new java.util.concurrent.CountDownLatch(100);
            var start = new java.util.concurrent.CountDownLatch(1);
            var futures = new ArrayList<Future<T>>();
            for (int i = 0; i < 100; i++) {
                int index = i;
                futures.add(threads.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return action.apply(index);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            var result = new ArrayList<T>();
            assertTimeoutPreemptively(Duration.ofSeconds(45), () -> {
                for (Future<T> future : futures) {
                    result.add(future.get(30, TimeUnit.SECONDS));
                }
            });
            return result;
        }
    }
}

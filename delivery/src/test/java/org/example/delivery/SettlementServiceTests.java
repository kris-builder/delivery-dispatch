package org.example.delivery;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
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
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "delivery.redis.distributed-lock.enabled=false")
@Import(TestcontainersConfiguration.class)
class SettlementServiceTests {
    @Autowired JdbcClient jdbc;
    @Autowired OperationReceipts operations;
    @Autowired SettlementLedgerService ledger;
    @Autowired SettlementReconcileService reconcile;
    @Autowired SettlementReconcileJob job;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @Test
    void concurrentAccrualReversalIsolationAndTPlusOne() throws Exception {
        LocalDate yesterday = BeijingTime.now().toLocalDate().minusDays(1);
        var dispatcher = principal(1, "NETWORK_DISPATCHER", 1, null);
        var otherNetwork = principal(2, "NETWORK_DISPATCHER", 2, null);
        var courier = principal(3, "NETWORK_COURIER", 1, 1L);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> seed(yesterday));

        var fees = concurrently(index -> ledger.accrueDeliveryFee(dispatcher, "00Ab", null, "s6-accrue-" + index));
        assertEquals(1, fees.stream().map(SettlementLedgerService.Entry::id).distinct().count());
        assertEquals("IDEMPOTENCY_KEY_REUSED", assertThrows(ApiProblems.Failure.class,
                () -> ledger.accrueDeliveryFee(dispatcher, "00Ab", new BigDecimal("2.00"), "s6-accrue-0")).code());
        var fee = fees.getFirst();
        assertEquals("1.50", fee.amount());
        assertEquals("CNY", fee.currency());
        assertEquals("1", fee.accountId());
        assertEquals("1", fee.sourceEventId());
        assertEquals(yesterday, fee.businessDate());
        assertEquals(1, count("SELECT COUNT(*) FROM settlement_ledger WHERE biz_type = 'DELIVERY_FEE'"));

        var penalty = ledger.recordPenalty(dispatcher, "00Ab", 1, new BigDecimal("20"), "synthetic", "s6-penalty");
        long penaltyId = Long.parseLong(penalty.id());
        var reversals = concurrently(index -> ledger.approveAppealReversal(dispatcher, penaltyId, "s6-appeal-" + index));
        assertEquals(1, reversals.stream().map(SettlementLedgerService.Entry::id).distinct().count());
        assertEquals("20.00", reversals.getFirst().amount());
        assertEquals(penalty.id(), reversals.getFirst().refLedgerId());
        var entries = ledger.queryLedger(dispatcher, 1L, yesterday, BeijingTime.now().toLocalDate(), 1, 20);
        assertEquals(3, entries.total());
        assertTrue(entries.items().contains(penalty));
        assertEquals("1.50", ledger.querySummary(dispatcher, 1L, yesterday, BeijingTime.now().toLocalDate()).netAmount());

        assertThrows(ApiProblems.Failure.class, () -> ledger.recordPenalty(courier, "00Ab", 1, BigDecimal.ONE, null, "s6-penalty"));
        assertThrows(ApiProblems.Failure.class, () -> ledger.approveAppealReversal(courier, penaltyId, "s6-appeal"));
        assertThrows(ApiProblems.Failure.class, () -> ledger.queryLedger(courier, 2L, yesterday, yesterday, 1, 20));
        assertThrows(ApiProblems.Failure.class, () -> ledger.approveAppealReversal(otherNetwork, penaltyId, "s6-appeal"));
        assertThrows(ApiProblems.Failure.class, () -> ledger.accrueDeliveryFee(otherNetwork, "00Ab", null, "s6-accrue"));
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
        assertEquals(diff.compensatedLedgerId(), ledger.accrueDeliveryFee(dispatcher, "00ab", null, "s6-after-compensation").id());
        assertEquals(4, count("SELECT COUNT(*) FROM settlement_ledger"));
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
                INSERT INTO worker_profile (id, unit_id, worker_no, kind, display_name)
                VALUES (1, 1, 'S6-1', 'NETWORK_COURIER', 'Courier'),
                       (2, 1, 'S6-2', 'NETWORK_COURIER', 'Other courier')
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, worker_id, login_name, password_hash, role_code)
                VALUES (1, 1, NULL, 'S6-1', 'fixture', 'NETWORK_DISPATCHER'),
                       (2, 2, NULL, 'S6-2', 'fixture', 'NETWORK_DISPATCHER'),
                       (3, 1, 1, 'S6-3', 'fixture', 'NETWORK_COURIER')
                """).update();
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
                    INSERT INTO delivery_result (parcel_id, event_id, kind, destination_snapshot, completed_at)
                    VALUES (:id, :id, 'DELIVERED_TO_RECIPIENT', 'Test address', :time)
                    """).param("id", id).param("time", time).update();
            jdbc.sql("""
                    INSERT INTO custody_handover (event_id, from_kind, from_worker_id, to_kind)
                    VALUES (:id, 'WORKER', 1, 'RECIPIENT')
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

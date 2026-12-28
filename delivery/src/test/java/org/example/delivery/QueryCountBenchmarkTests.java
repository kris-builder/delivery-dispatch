package org.example.delivery;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.EmployeeSessionTests.TEMP;
import static org.example.delivery.EmployeeSessionTests.UPDATED;
import static org.junit.jupiter.api.Assertions.assertEquals;

@Import({TestcontainersConfiguration.class, QueryCountBenchmarkTests.SqlCounterConfig.class})
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "delivery.employee.session-timeout=31m"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QueryCountBenchmarkTests {
    private static final String BATCHES = "/staff/inbound-batches";
    private static final String PICKUPS = "/staff/me/pickups";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;

    static final SqlCounter COUNTER = new SqlCounter();

    @BeforeAll
    void setupDataset() throws Exception {
        for (String name : new String[]{"dispatcher-zhou", "operator-xu"}) {
            try (var client = new AuthHttpClient(port)) {
                expect(200, client.login(name, TEMP));
                expect(200, client.post("/employee-auth/password-changes",
                        Map.of("temporaryPassword", TEMP, "newPassword", UPDATED), client.csrf()));
            }
        }
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
                SELECT u.id, w.id, 'bench-chen', :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE
                FROM org_unit u JOIN worker_profile w ON w.unit_id = u.id
                WHERE u.code = 'JIANGAN-DEMO' AND w.worker_no = 'courier-chen'
                """).param("hash", passwords.encode(UPDATED)).update();
        try (var dispatcher = login("dispatcher-zhou")) {
            String eastId = jdbc.sql("""
                    SELECT CAST(a.id AS CHAR) FROM delivery_area a JOIN org_unit u ON u.id = a.network_id
                    WHERE u.code = 'JIANGAN-DEMO' AND a.code = 'EAST'
                    """).query(String.class).single();
            expect(201, dispatcher.post("/staff/area-rules", Map.of(
                    "street", "基准测试街", "community", "基准东区小区", "areaId", eastId), dispatcher.csrf()));
        }
        LocalDate today = BeijingTime.today();
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :day, 'BENCH-DAY', :start, :end FROM org_unit WHERE code = 'JIANGAN-DEMO'
                """).param("day", today).param("start", today.atTime(8, 0)).param("end", today.atTime(18, 0)).update();
        jdbc.sql("""
                INSERT INTO shift_member (shift_id, worker_id, duty_status)
                SELECT s.id, w.id, 'ON_DUTY' FROM duty_shift s JOIN org_unit u ON u.id = s.unit_id
                JOIN worker_profile w ON w.unit_id = u.id
                WHERE u.code = 'JIANGAN-DEMO' AND s.code = 'BENCH-DAY' AND w.worker_no = 'courier-chen'
                """).update();
    }

    @Test
    void measuresSqlAndHttpCountsAcrossFourCoreScenarios() throws Exception {
        var parcels = new ArrayList<Map<String, String>>();
        var waybills = new ArrayList<String>();
        for (int i = 1; i <= 101; i++) {
            String wb = String.format("00072609%04d", i);
            waybills.add(wb);
            parcels.add(Map.of("waybillNo", wb, "street", "基准测试街", "community", "基准东区小区"));
        }

        try (var dispatcher = login("dispatcher-zhou"); var operator = login("operator-xu");
             var chen = login("bench-chen")) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "BENCH-101",
                    "parcels", parcels), dispatcher.csrf())).path("id").asText();
            for (String wb : waybills) {
                DraftPlanHttpTests.confirmHome(jdbc, wb);
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", wb), operator.csrf(), "bench-in-" + wb));
            }

            // Pick up parcel #101 for single signoff scenario
            var pickedSingle = expect(201, chen.post(PICKUPS, Map.of("waybillNo", waybills.get(100)),
                    chen.csrf(), "bench-pick-single"));
            String singleParcelId = pickedSingle.path("parcelId").asText();

            // 1. 普通查件 (1 GET)
            COUNTER.reset();
            expect(200, operator.get("/staff/parcels?waybillNo=" + waybills.get(100)));
            var s1 = COUNTER.snapshot("1_normal_lookup", 1);

            // 2. 单票签收 (1 POST with reused CSRF token)
            var singleCsrf = chen.csrf();
            COUNTER.reset();
            expect(200, chen.post("/staff/parcels/" + singleParcelId + "/delivery-results",
                    Map.of("signType", "SELF"), singleCsrf, "bench-sign-single"));
            var s2 = COUNTER.snapshot("2_single_signoff", 1);

            // 3. 连续 100 次扫码领件 (100 POSTs with reused CSRF token)
            var pickupCsrf = chen.csrf();
            var pickedIds = new ArrayList<String>();
            COUNTER.reset();
            for (int i = 0; i < 100; i++) {
                var p = expect(201, chen.post(PICKUPS, Map.of("waybillNo", waybills.get(i)),
                        pickupCsrf, "bench-pick-" + i));
                pickedIds.add(p.path("parcelId").asText());
            }
            var s3 = COUNTER.snapshot("3_100_pickup_scans", 100);

            // 4. 100 票批量签收 (1 POST)
            var batchItems = new ArrayList<Map<String, String>>();
            for (int i = 0; i < 100; i++) {
                batchItems.add(Map.of("clientEventId", "bench-bsign-" + i, "parcelId", pickedIds.get(i), "signType", "SELF"));
            }
            var batchCsrf = chen.csrf();
            COUNTER.reset();
            var batchRes = expect(200, chen.post("/staff/delivery-signoffs/batch",
                    Map.of("items", batchItems), batchCsrf));
            assertEquals(100, batchRes.path("succeeded").size());
            var s4 = COUNTER.snapshot("4_100_batch_signoff", 1);

            System.out.println("=== BENCHMARK_METRICS_START ===");
            for (var s : List.of(s1, s2, s3, s4)) {
                System.out.println(s);
            }
            System.out.println("=== BENCHMARK_METRICS_END ===");

            // Verify disabled account immediately fails next protected request while history remains queryable.
            jdbc.sql("UPDATE employee_account SET status = 'DISABLED' WHERE login_name = 'bench-chen'").update();
            try {
                expect(401, chen.get("/staff/me/pickup-items"));
                var trace = expect(200, operator.get("/staff/parcels?waybillNo=" + waybills.get(100)));
                assertEquals("DELIVERED", trace.path("displayState").asText());
            } finally {
                jdbc.sql("UPDATE employee_account SET status = 'ACTIVE' WHERE login_name = 'bench-chen'").update();
            }

            // Verify inactive worker_profile is rejected with 403 even on different-key duplicate pickup.
            expect(200, chen.login("bench-chen", UPDATED));
            String wbDup = "000726099901";
            String dupBatch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "BENCH-DUP-GUARD",
                    "parcels", List.of(Map.of("waybillNo", wbDup, "street", "基准测试街", "community", "基准东区小区"))),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, wbDup);
            expect(201, operator.post(BATCHES + "/" + dupBatch + "/receipts",
                    Map.of("waybillNo", wbDup), operator.csrf(), "bench-dup-in"));
            expect(201, chen.post(PICKUPS, Map.of("waybillNo", wbDup), chen.csrf(), "bench-dup-p1"));
            jdbc.sql("UPDATE worker_profile SET active = FALSE WHERE worker_no = 'courier-chen'").update();
            try {
                expect(403, chen.post(PICKUPS, Map.of("waybillNo", wbDup), chen.csrf(), "bench-dup-p2-inactive"));
            } finally {
                jdbc.sql("UPDATE worker_profile SET active = TRUE WHERE worker_no = 'courier-chen'").update();
            }
        }
    }

    private AuthHttpClient login(String username) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.login(username, UPDATED));
        return client;
    }

    static final class SqlCounter {
        final AtomicInteger total = new AtomicInteger();
        final AtomicInteger employeeAccount = new AtomicInteger();
        final AtomicInteger passwordHashSelected = new AtomicInteger();
        final AtomicInteger workerProfileCheck = new AtomicInteger();

        void reset() {
            total.set(0);
            employeeAccount.set(0);
            passwordHashSelected.set(0);
            workerProfileCheck.set(0);
        }

        void record(String sql) {
            if (sql == null) return;
            String lower = sql.toLowerCase();
            total.incrementAndGet();
            if (lower.contains("from employee_account")) {
                employeeAccount.incrementAndGet();
                if (lower.contains("password_hash")) {
                    passwordHashSelected.incrementAndGet();
                }
            } else if (lower.contains("worker_profile")) {
                workerProfileCheck.incrementAndGet();
            }
        }

        String snapshot(String scenario, int httpCalls) {
            return String.format("%s | http=%d | totalSql=%d | accountSql=%d (withPasswordHash=%d) | workerProfileSql=%d",
                    scenario, httpCalls, total.get(), employeeAccount.get(), passwordHashSelected.get(), workerProfileCheck.get());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SqlCounterConfig {
        @Bean
        static BeanPostProcessor countingDataSourcePostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof DataSource ds && !(Proxy.isProxyClass(ds.getClass()))) {
                        return Proxy.newProxyInstance(
                                DataSource.class.getClassLoader(),
                                new Class<?>[]{DataSource.class},
                                (proxy, method, args) -> {
                                    Object res = method.invoke(ds, args);
                                    if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                                        return Proxy.newProxyInstance(
                                                Connection.class.getClassLoader(),
                                                new Class<?>[]{Connection.class},
                                                (cProxy, cMethod, cArgs) -> {
                                                    if ("prepareStatement".equals(cMethod.getName()) && cArgs != null && cArgs.length > 0 && cArgs[0] instanceof String sql) {
                                                        COUNTER.record(sql);
                                                    }
                                                    return cMethod.invoke(conn, cArgs);
                                                });
                                    }
                                    return res;
                                });
                    }
                    return bean;
                }
            };
        }
    }
}

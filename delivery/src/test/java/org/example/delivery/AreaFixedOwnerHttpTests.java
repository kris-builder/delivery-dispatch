package org.example.delivery;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.example.delivery.redis.ReadCache;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.*;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "delivery.cache.enabled=true",
                "delivery.cache.namespace=fixed-owner-http"})
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AreaFixedOwnerHttpTests {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry properties) {
        REDIS.start();
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired ReadCache cache;
    long network, east, west, chen, liu;

    @BeforeAll
    void setup() throws Exception {
        for (String name : List.of("dispatcher-zhou", "operator-xu", "dispatcher-other", "station-leader-a")) activate(port, name);
        network = id("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'");
        east = id("SELECT id FROM delivery_area WHERE network_id=" + network + " AND code='EAST'");
        west = id("SELECT id FROM delivery_area WHERE network_id=" + network + " AND code='WEST'");
        chen = worker("courier-chen");
        liu = worker("courier-liu");
        addCourier(chen, "fixed-chen", "ACTIVE");
        addCourier(liu, "fixed-liu", "ACTIVE");
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street","固定负责人测试街","community","东区一栋","areaId",Long.toString(east)), dispatcher.csrf()));
        }
    }

    @Test
    void changesOnlyNewAssignmentsAndPreservesLeaveAndSubstitutePriority() throws Exception {
        receive("FIXED-OLD", "FIXED-BATCH-OLD");
        receive("FIXED-HELD", "FIXED-BATCH-HELD");
        try (var courier = login(port, "fixed-chen"); var dispatcher = login(port, "dispatcher-zhou")) {
            expect(201, courier.post("/staff/me/pickups", Map.of("waybillNo","FIXED-HELD"), courier.csrf(), "fixed-picked"));
            String old = snapshot("FIXED-OLD"), held = snapshot("FIXED-HELD");
            var original = expect(200, dispatcher.get(path(east)));
            assertEquals(Long.toString(chen), original.path("workerId").asText());
            assertEquals(Long.toString(chen), listOwner(dispatcher,east));
            String initialGeneration = cache.scope("areas:" + network);
            assertNotNull(initialGeneration);

            var result = expect(200, dispatcher.post(path(east), Map.of("workerId",Long.toString(liu),
                    "expectedVersion",original.path("version").asText()), dispatcher.csrf(), "fixed-change-east"));
            assertEquals(Long.toString(liu), result.path("workerId").asText());
            assertNotEquals(original.path("version").asText(), result.path("version").asText());
            assertNotEquals(initialGeneration, cache.scope("areas:" + network));
            assertEquals(Long.toString(liu), listOwner(dispatcher,east));
            new ResourceDatabasePopulator(new ClassPathResource("demo/identity-demo-fixed-owner.sql")).execute(dataSource);
            assertEquals(result,expect(200,dispatcher.get(path(east))), "Demo restart never overwrites a configured owner");
            assertEquals(old,snapshot("FIXED-OLD"));
            assertEquals(held,snapshot("FIXED-HELD"));

            receive("FIXED-NEW", "FIXED-BATCH-NEW");
            assertEquals(liu, assigned("FIXED-NEW"));
            String day = BeijingTime.today().toString();
            expect(200, dispatcher.post("/staff/area-substitutes", Map.of("areaId",Long.toString(east),
                    "workerId",Long.toString(chen),"serviceDate",day), dispatcher.csrf()));
            receive("FIXED-SUB", "FIXED-BATCH-SUB");
            assertEquals(chen, assigned("FIXED-SUB"));
            expect(200, dispatcher.post("/staff/courier-leaves", Map.of("workerId",Long.toString(liu),
                    "startDate",day,"endDate",day), dispatcher.csrf()));
            receive("FIXED-SUB-LEAVE","FIXED-BATCH-SUB-LEAVE");
            assertEquals(chen, assigned("FIXED-SUB-LEAVE"));
            // Make the substitute unavailable as well. The fixed owner and both earlier assignments stay unchanged.
            expect(200, dispatcher.post("/staff/courier-leaves", Map.of("workerId",Long.toString(chen),
                    "startDate",day,"endDate",day), dispatcher.csrf()));
            receive("FIXED-NOBODY", "FIXED-BATCH-NOBODY");
            assertEquals(0L, assigned("FIXED-NOBODY"));
            assertEquals(Long.toString(liu), expect(200,dispatcher.get(path(east))).path("workerId").asText());
            assertEquals(old,snapshot("FIXED-OLD"));
            assertEquals(held,snapshot("FIXED-HELD"));
        } finally {
            jdbc.sql("UPDATE courier_leave SET status='CANCELLED' WHERE worker_id IN (:workers)")
                    .param("workers", List.of(chen, liu)).update();
            jdbc.sql("DELETE FROM area_substitute WHERE area_id=:area").param("area",east).update();
        }
    }

    @Test
    void deniesForeignInactiveAndNonCourierTargetsAndReplaysConcurrentIdenticalRequest() throws Exception {
        long foreignArea = id("SELECT a.id FROM delivery_area a JOIN org_unit u ON u.id=a.network_id WHERE u.code='OTHER-DEMO'");
        long foreignWorker = id("SELECT id FROM worker_profile WHERE worker_no='courier-wang'");
        jdbc.sql("INSERT INTO delivery_area(network_id,code,name,active) VALUES (:n,'OWNER-INACTIVE','停用片区',FALSE)")
                .param("n",network).update();
        long inactiveArea = id("SELECT id FROM delivery_area WHERE code='OWNER-INACTIVE'");
        long inactive = addProfile("fixed-inactive", false);
        long unlinked = addProfile("fixed-unlinked", true);
        long disabled = addProfile("fixed-disabled", true);
        long wrongRole = addProfile("fixed-wrong-role", true);
        jdbc.sql("INSERT INTO worker_profile(unit_id,worker_no,kind,display_name) VALUES (:n,'fixed-wrong-kind','TRANSFER_DRIVER','历史司机')")
                .param("n",network).update();
        long wrongKind = worker("fixed-wrong-kind");
        addCourier(wrongKind, "fixed-wrong-kind-acc", "ACTIVE");
        jdbc.sql("""
                INSERT INTO employee_account(unit_id,worker_id,login_name,password_hash,role_code,status,must_change_password)
                SELECT :n,:w,'fixed-wrong-role-acc',password_hash,'NETWORK_TRANSFER_DRIVER','ACTIVE',FALSE
                FROM employee_account WHERE login_name='operator-xu'
                """).param("n",network).param("w",wrongRole).update();
        addCourier(inactive, "fixed-inactive-acc", "ACTIVE");
        addCourier(disabled, "fixed-disabled-acc", "DISABLED");
        try (var dispatcher = login(port,"dispatcher-zhou"); var second = login(port,"dispatcher-zhou");
             var substituteDispatcher = login(port,"dispatcher-zhou");
             var operator = login(port,"operator-xu"); var other = login(port,"dispatcher-other");
             var station = login(port,"station-leader-a")) {
            var before = expect(200,dispatcher.get(path(west)));
            String version = before.path("version").asText();
            var body = Map.of("workerId",Long.toString(chen),"expectedVersion",version);
            expect(403,operator.get(path(west)));
            expect(403,operator.post(path(west),body,operator.csrf(),"owner-forbidden-op"));
            expect(403,station.post(path(west),body,station.csrf(),"owner-forbidden-station"));
            expect(404,other.post(path(west),body,other.csrf(),"owner-forbidden-other"));
            expect(404,dispatcher.get(path(foreignArea)));
            expect(404,dispatcher.post(path(inactiveArea),body,dispatcher.csrf(),"owner-inactive-area"));
            expect(403,dispatcher.post(path(west),body,null,"owner-no-csrf"));
            for (long invalid : List.of(foreignWorker,inactive,unlinked,disabled,wrongRole,wrongKind)) {
                assertEquals("INVALID_COURIER", expect(400,dispatcher.post(path(west),
                        Map.of("workerId",Long.toString(invalid),"expectedVersion",version),dispatcher.csrf(),"invalid-owner-"+invalid))
                        .path("code").asText());
            }
            var eligible = expect(200,dispatcher.get("/staff/shift-couriers?pageSize=100"));
            var ids = eligible.path("items").valueStream().map(row -> row.path("id").asLong()).toList();
            assertTrue(ids.contains(chen) && ids.contains(liu));
            assertFalse(ids.contains(foreignWorker) || ids.contains(inactive) || ids.contains(unlinked) || ids.contains(disabled)
                    || ids.contains(wrongRole) || ids.contains(wrongKind));
            assertEquals(before,expect(200,dispatcher.get(path(west))));

            var csrfA = dispatcher.csrf();
            var csrfB = second.csrf();
            var csrfSub = substituteDispatcher.csrf();
            var gate = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(3)) {
                var a = pool.submit(() -> { gate.await(); return expect(200,dispatcher.post(path(west),body,csrfA,"fixed-concurrent")); });
                var b = pool.submit(() -> { gate.await(); return expect(200,second.post(path(west),body,csrfB,"fixed-concurrent")); });
                // Same-area substitute uses area→worker order too; all must commit without deadlock.
                var substitute = pool.submit(() -> { gate.await(); return substituteDispatcher.post("/staff/area-substitutes",
                        Map.of("areaId",Long.toString(west),"workerId",Long.toString(chen),
                                "serviceDate",BeijingTime.today().toString()),csrfSub).statusCode(); });
                gate.countDown();
                assertEquals(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
                assertEquals(200,substitute.get(20,TimeUnit.SECONDS));
            }
            assertEquals(chen,id("SELECT fixed_worker_id FROM delivery_area WHERE id="+west));
            assertEquals(1,id("SELECT COUNT(*) FROM operation_receipt WHERE command='AREA_FIXED_OWNER_CHANGE' AND operation_key='fixed-concurrent'"));
            var changed = expect(200,dispatcher.get(path(west)));
            String changeVersion = changed.path("version").asText();
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409,dispatcher.post(path(west),Map.of(
                    "workerId",Long.toString(liu),"expectedVersion",version),dispatcher.csrf(),"fixed-concurrent")).path("code").asText());
            assertEquals("FIXED_OWNER_VERSION_CONFLICT", expect(409,dispatcher.post(path(west),Map.of(
                    "workerId",Long.toString(liu),"expectedVersion",version),dispatcher.csrf(),"fixed-stale")).path("code").asText());
            assertEquals(changed,expect(200,dispatcher.post(path(west),Map.of(
                    "workerId",Long.toString(chen),"expectedVersion",changeVersion),dispatcher.csrf(),"fixed-noop")));

            // A delayed retry of a prior successful operation returns its original receipt, without reverting the later owner.
            var later = expect(200,dispatcher.post(path(west),Map.of("workerId",Long.toString(liu),
                    "expectedVersion",changeVersion),dispatcher.csrf(),"fixed-later"));
            String afterLaterGeneration = cache.scope("areas:" + network);
            assertEquals(changed,expect(200,dispatcher.post(path(west),body,dispatcher.csrf(),"fixed-concurrent")));
            assertEquals(later,expect(200,dispatcher.get(path(west))));
            assertEquals(liu,id("SELECT fixed_worker_id FROM delivery_area WHERE id="+west));
            assertEquals(afterLaterGeneration,cache.scope("areas:" + network));

            // Two distinct requests from the same non-null version, both genuinely changing it.
            long third = addProfile("fixed-third", true);
            addCourier(third,"fixed-third-acc","ACTIVE");
            String sharedVersion = later.path("version").asText();
            var competing = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> { competing.await(); return dispatcher.post(path(west),Map.of(
                        "workerId",Long.toString(chen),"expectedVersion",sharedVersion),csrfA,"fixed-rival-chen"); });
                var b = pool.submit(() -> { competing.await(); return second.post(path(west),Map.of(
                        "workerId",Long.toString(third),"expectedVersion",sharedVersion),csrfB,"fixed-rival-third"); });
                competing.countDown();
                var ra = a.get(20,TimeUnit.SECONDS);
                var rb = b.get(20,TimeUnit.SECONDS);
                assertEquals(List.of(200,409), java.util.stream.Stream.of(ra.statusCode(),rb.statusCode()).sorted().toList());
                assertEquals("FIXED_OWNER_VERSION_CONFLICT",expect(409,ra.statusCode()==409?ra:rb).path("code").asText());
                assertEquals(ra.statusCode()==200?chen:third,id("SELECT fixed_worker_id FROM delivery_area WHERE id="+west));
            }

            jdbc.sql("INSERT INTO delivery_area(network_id,code,name) VALUES (:n,'OWNER-UNSET','未配置片区')")
                    .param("n",network).update();
            long unset = id("SELECT id FROM delivery_area WHERE code='OWNER-UNSET'");
            var empty = expect(200,dispatcher.get(path(unset)));
            assertTrue(empty.path("workerId").isNull());
            assertTrue(empty.path("version").isNull());
            var first = new java.util.HashMap<String,Object>();
            first.put("workerId",Long.toString(liu));
            first.put("expectedVersion",null);
            var rival = new java.util.HashMap<String,Object>(first);
            rival.put("workerId",Long.toString(chen));
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> { start.await(); return dispatcher.post(path(unset),first,csrfA,"fixed-unset-liu"); });
                var b = pool.submit(() -> { start.await(); return second.post(path(unset),rival,csrfB,"fixed-unset-chen"); });
                start.countDown();
                var ra = a.get(20,TimeUnit.SECONDS);
                var rb = b.get(20,TimeUnit.SECONDS);
                assertEquals(List.of(200,409), java.util.stream.Stream.of(ra.statusCode(), rb.statusCode()).sorted().toList());
                long winner = ra.statusCode() == 200 ? liu : chen;
                assertEquals("FIXED_OWNER_VERSION_CONFLICT", expect(409,ra.statusCode() == 409 ? ra : rb).path("code").asText());
                assertEquals(winner,id("SELECT fixed_worker_id FROM delivery_area WHERE id="+unset));
            }
        }
    }

    private void receive(String waybill, String source) throws Exception {
        try (var dispatcher = login(port,"dispatcher-zhou"); var operator = login(port,"operator-xu")) {
            var batch = expect(201,dispatcher.post(BATCHES,manifest(source,List.of(Map.of("waybillNo",waybill,
                    "street","固定负责人测试街","community","东区一栋"))),dispatcher.csrf()));
            InboundBatchTests.confirmHome(jdbc,waybill);
            expect(201,operator.post(BATCHES+"/"+batch.path("id").asText()+"/receipts",Map.of("waybillNo",waybill),
                    operator.csrf(),"recv-"+waybill));
        }
    }
    private static String path(long area) { return "/staff/areas/"+area+"/fixed-owner"; }
    private long id(String sql) { return jdbc.sql(sql).query(Long.class).single(); }
    private long worker(String no) { return jdbc.sql("SELECT id FROM worker_profile WHERE unit_id=:n AND worker_no=:no")
            .param("n",network).param("no",no).query(Long.class).single(); }
    private long assigned(String waybill) { return jdbc.sql("SELECT COALESCE(assigned_worker_id,0) FROM parcel WHERE waybill_no=:wb")
            .param("wb",waybill).query(Long.class).single(); }
    private String snapshot(String waybill) { return jdbc.sql("""
            SELECT CONCAT_WS('|',assigned_worker_id,assigned_event_id,COALESCE(pickup_event_id,-1),
                       holder_kind,COALESCE(holder_worker_id,-1),stage,version,updated_at)
            FROM parcel WHERE waybill_no=:wb
            """).param("wb",waybill).query(String.class).single(); }
    private String listOwner(AuthHttpClient dispatcher, long area) throws Exception {
        return expect(200,dispatcher.get("/staff/areas")).path("items").valueStream()
                .filter(a->a.path("id").asLong()==area).findFirst().orElseThrow().at("/regularWorker/id").asText();
    }
    private long addProfile(String name, boolean active) {
        jdbc.sql("INSERT INTO worker_profile(unit_id,worker_no,kind,display_name,active) VALUES (:n,:name,'NETWORK_COURIER',:name,:active)")
                .param("n",network).param("name",name).param("active",active).update();
        return worker(name);
    }
    private void addCourier(long worker, String login, String status) {
        jdbc.sql("""
                INSERT INTO employee_account(unit_id,worker_id,login_name,password_hash,role_code,status,must_change_password)
                SELECT :n,:w,:login,password_hash,'NETWORK_COURIER',:status,FALSE
                FROM employee_account WHERE login_name='operator-xu'
                """).param("n",network).param("w",worker).param("login",login).param("status",status).update();
    }
}

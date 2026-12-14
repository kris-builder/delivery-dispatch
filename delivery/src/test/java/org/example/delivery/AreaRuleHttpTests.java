package org.example.delivery;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.example.delivery.redis.DistributedLockService;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.web.ApiProblems;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import org.example.delivery.fulfillment.InboundAreaMatcher;
import org.example.delivery.fulfillment.InboundAreaMatcher.Area;
import org.example.delivery.fulfillment.InboundAreaMatcher.Match;
import org.example.delivery.fulfillment.InboundAreaMatcher.PendingReason;
import org.example.delivery.station.AreaRules;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.EmployeeSessionTests.TEMP;
import static org.example.delivery.EmployeeSessionTests.UPDATED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "delivery.employee.session-timeout=32m"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class AreaRuleHttpTests {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry properties) {
        REDIS.start();
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired ReadCache cache;
    @Autowired StringRedisTemplate redis;
    @Autowired DistributedLockService locks;
    private static final String RULES = "/staff/area-rules";
    private static final String GRID_RULES = "/staff/area-grid-rules";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired InboundAreaMatcher matcher;
    @Autowired AreaRules station;

    @BeforeAll
    void activateAccounts() throws Exception {
        for (String name : new String[]{"dispatcher-zhou", "operator-xu", "dispatcher-other"}) {
            try (var client = new AuthHttpClient(port)) {
                expect(200, client.login(name, TEMP));
                expect(200, client.post("/employee-auth/password-changes",
                        Map.of("temporaryPassword", TEMP, "newPassword", UPDATED), client.csrf()));
            }
        }
    }

    @Test
    void nearestAndFenceUseNetworkScopedPickupPoints() throws Exception {
        try (var dispatcher = new AuthHttpClient(port); var foreign = new AuthHttpClient(port)) {
            long unit = expect(200, dispatcher.login("dispatcher-zhou", UPDATED)).path("unitId").asLong();
            expect(200, foreign.login("dispatcher-other", UPDATED));
            String area = areaId(dispatcher, 0);
            long near = insertLocatedStation(unit, area, "GEO-NEAR", 114.3005);
            long far = insertLocatedStation(unit, area, "GEO-FAR", 114.305);
            String coordinates = "longitude=114.3&latitude=30.6";
            String path = "/staff/pickup-points";
            var nearest = expect(200, dispatcher.get(path + "/nearest?" + coordinates + "&radiusMeters=1000")).path("items");
            assertEquals(Long.toString(near), nearest.get(0).path("pickupPointId").asText());
            assertEquals(Long.toString(far), nearest.get(1).path("pickupPointId").asText());
            assertTrue(nearest.get(0).path("distanceMeters").asDouble() < nearest.get(1).path("distanceMeters").asDouble());
            assertTrue(expect(200, dispatcher.get(path + "/" + near + "/fence-check?" + coordinates)).path("inside").asBoolean());
            assertEquals(false, expect(200, dispatcher.get(path + "/" + far + "/fence-check?" + coordinates)).path("inside").asBoolean());
            expect(404, foreign.get(path + "/" + near + "/fence-check?" + coordinates));
            String commandStats = REDIS.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
            assertTrue(commandStats.contains("cmdstat_geosearch:calls=1,"), commandStats);
            assertTrue(commandStats.contains("cmdstat_geodist:calls=2,"), commandStats);
            String nearestPath = path + "/nearest?" + coordinates + "&radiusMeters=1000";
            var docker = org.testcontainers.DockerClientFactory.instance().client();
            docker.pauseContainerCmd(REDIS.getContainerId()).exec();
            try {
                var degraded = expect(200, dispatcher.get(nearestPath)).path("items");
                assertEquals(Long.toString(near), degraded.get(0).path("pickupPointId").asText());
                assertEquals(nearest.get(0).path("distanceMeters").asDouble(),
                        degraded.get(0).path("distanceMeters").asDouble(), 2);
                expect(200, dispatcher.get(RULES));
            } finally {
                docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
            }
        }
    }

    @Test
    void cachesMissingOwnedRuleAndExpiresTheSentinel() throws Exception {
        try (var dispatcher = new AuthHttpClient(port)) {
            long unit = expect(200, dispatcher.login("dispatcher-zhou", UPDATED)).path("unitId").asLong();
            String key = cache.scope("areas:" + unit) + "rule:9223372036854775807";
            expect(404, dispatcher.get(RULES + "/9223372036854775807"));
            assertEquals("", redis.opsForValue().get(key));
            Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
            expect(404, dispatcher.get(RULES + "/9223372036854775807"));
            assertTrue(ttl != null && ttl > 0 && ttl <= 12);
            assertTrue(redis.getExpire(key, TimeUnit.SECONDS) <= ttl);
        }
    }

    private long insertLocatedStation(long unit, String area, String code, double longitude) {
        jdbc.sql("""
                INSERT INTO org_unit (kind, code, name, timezone, parent_id)
                VALUES ('PICKUP_STATION', :code, :code, 'Asia/Shanghai', :unit)
                """).param("code", code).param("unit", unit).update();
        var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO pickup_point (network_id, site_unit_id, area_id, kind, name, address, longitude, latitude)
                VALUES (:unit, (SELECT id FROM org_unit WHERE code = :code), :area, 'PICKUP_STATION', :code, '合成地址',
                        :longitude, 30.6)
                """).param("unit", unit).param("area", area).param("code", code).param("longitude", longitude)
                .update(key, "id");
        return key.getKey().longValue();
    }

    @Test
    void redisLockRejectsConcurrentOwnerAndCanBeAcquiredAgainAfterRelease() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var owner = executor.submit(() -> locks.withLock("test:release", Duration.ofSeconds(1), () -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                return "committed";
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                org.junit.jupiter.api.Assertions.assertThrows(ApiProblems.Failure.class,
                        () -> locks.withLock("test:release", Duration.ofMillis(100), () -> "unexpected"));
            } finally {
                release.countDown();
            }
            assertEquals("committed", owner.get(5, TimeUnit.SECONDS));
            assertEquals("next", locks.withLock("test:release", Duration.ofSeconds(1), () -> "next"));
        }
    }

    @Test
    void duplicateAddressKeepsOriginalRuleAndExplicitUpdateUsesNewArea() throws Exception {
        try (var dispatcher = new AuthHttpClient(port)) {
            var session = expect(200, dispatcher.login("dispatcher-zhou", UPDATED));
            String actor = session.path("employeeId").asText();
            String east = areaId(dispatcher, 0);
            String west = areaId(dispatcher, 1);
            var created = expect(201, dispatcher.post(RULES, rule("百步亭花园", east), dispatcher.csrf()));
            String id = created.path("id").asText();
            assertEquals("东片区", created.path("areaName").asText());
            assertEquals(id, expect(200, dispatcher.get(RULES + "/" + id)).path("id").asText());
            String scope = cache.scope("areas:" + session.path("unitId").asLong());
            assertTrue(redis.hasKey(scope + "rule:" + id));
            jdbc.sql("UPDATE area_rule SET active = FALSE WHERE id = :id").param("id", id).update();
            assertTrue(expect(200, dispatcher.get(RULES + "/" + id)).path("active").asBoolean());
            assertEquals("AREA_RULE_CONFLICT", expect(409, dispatcher.post(RULES, rule("百步亭花园", west),
                    dispatcher.csrf())).path("code").asText());
            assertEquals(east, ruleArea(id));

            var updated = expect(200, dispatcher.patch(RULES + "/" + id,
                    Map.of("areaId", west, "active", true), dispatcher.csrf()));
            assertEquals(id, updated.path("id").asText());
            assertEquals("西片区", updated.path("areaName").asText());
            assertEquals(west, ruleArea(id));
            assertNotEquals(scope, cache.scope("areas:" + session.path("unitId").asLong()));
            assertEquals(west, expect(200, dispatcher.get(RULES + "/" + id)).path("areaId").asText());
            assertEquals(new Match(new Area(Long.parseLong(west), "西片区"), null),
                    matcher.match(session.path("unitId").asLong(), "后湖大道", "百步亭花园"));
            assertEquals(actor, jdbc.sql("SELECT updated_by FROM area_rule WHERE id = :id")
                    .param("id", id).query(String.class).single());
        }
    }

    @Test
    void matchesAddressesForTheTrustedNetworkAndRechecksAreaStatus() throws Exception {
        try (var dispatcher = new AuthHttpClient(port); var foreign = new AuthHttpClient(port)) {
            long network = expect(200, dispatcher.login("dispatcher-zhou", UPDATED)).path("unitId").asLong();
            long foreignNetwork = expect(200, foreign.login("dispatcher-other", UPDATED)).path("unitId").asLong();
            String west = areaId(dispatcher, 1);
            String community = "安居苑A区";
            String street = "网点隔离测试街";
            String id = expect(201, dispatcher.post(RULES,
                    Map.of("street", street, "community", community, "areaId", west), dispatcher.csrf())).path("id").asText();
            assertEquals(new Match(new Area(Long.parseLong(west), "西片区"), null),
                    matcher.match(network, street, community));
            assertEquals(new Match(null, PendingReason.MISSING_ADDRESS), matcher.match(network, street, " "));
            assertEquals(new Match(null, PendingReason.NO_EFFECTIVE_RULE), matcher.match(foreignNetwork, street, community));
            String otherArea = areaId(foreign, 0);
            expect(201, foreign.post(RULES,
                    Map.of("street", street, "community", community, "areaId", otherArea), foreign.csrf()));
            assertEquals(new Match(new Area(Long.parseLong(otherArea), "对照网点东片区"), null),
                    matcher.match(foreignNetwork, street, community));
            assertEquals("西片区", station.findActiveArea(network, Long.parseLong(west)).orElseThrow().name());
            assertTrue(station.findActiveArea(foreignNetwork, Long.parseLong(west)).isEmpty());

            jdbc.sql("UPDATE delivery_area SET active = FALSE WHERE id = :id").param("id", west).update();
            try {
                assertEquals(new Match(null, PendingReason.MATCH_UNCONFIRMED), matcher.match(network, street, community));
                assertTrue(station.findActiveArea(network, Long.parseLong(west)).isEmpty());
                expect(200, dispatcher.patch(RULES + "/" + id, Map.of("areaId", west, "active", false), dispatcher.csrf()));
                assertEquals(new Match(null, PendingReason.NO_EFFECTIVE_RULE), matcher.match(network, street, community));
            } finally {
                jdbc.sql("UPDATE delivery_area SET active = TRUE WHERE id = :id").param("id", west).update();
            }
        }
    }

    @Test
    void normalizesAddressesAndOnlyUsesUnambiguousStreetFallback() throws Exception {
        try (var dispatcher = InboundBatchTests.login(port, "dispatcher-zhou")) {
            long network = expect(200, dispatcher.get("/auth/session")).path("unitId").asLong();
            String east = areaId(dispatcher, 0);
            String west = areaId(dispatcher, 1);
            String street = "自动 分堆路";
            String first = expect(201, dispatcher.post(RULES,
                    Map.of("street", street, "community", "海棠小区三期", "areaId", east),
                    dispatcher.csrf())).path("id").asText();
            var eastMatch = new Match(new Area(Long.parseLong(east), "东片区"), null);
            var westMatch = new Match(new Area(Long.parseLong(west), "西片区"), null);
            assertEquals(eastMatch, matcher.match(network, "自动分堆路", "未登记小区"));
            expect(201, dispatcher.post(RULES,
                    Map.of("street", street, "community", "梧桐", "areaId", west), dispatcher.csrf()));
            assertEquals(eastMatch, matcher.match(network, "自动　分堆路", "海 棠2期小区"));
            assertEquals(PendingReason.NO_EFFECTIVE_RULE, matcher.match(network, "自动分堆路", "未登记小区").pendingReason());
            expect(200, dispatcher.patch(RULES + "/" + first, Map.of("areaId", east, "active", false), dispatcher.csrf()));
            assertEquals(westMatch, matcher.match(network, "自动分堆路", "未登记小区"));
        }
    }

    @Test
    void gridRulesUseFullCodeBeforeTailAndBrandSpecificBeforeGeneric() throws Exception {
        try (var dispatcher = InboundBatchTests.login(port, "dispatcher-zhou");
             var operator = InboundBatchTests.login(port, "operator-xu");
             var foreign = InboundBatchTests.login(port, "dispatcher-other")) {
            String east = areaId(dispatcher, 0);
            String west = areaId(dispatcher, 1);
            String foreignArea = areaId(foreign, 0);
            Map<String, String> genericTail = Map.of("gridCode", "03", "areaId", west);
            expect(403, operator.get(GRID_RULES));
            expect(403, dispatcher.post(GRID_RULES, genericTail, null));
            expect(400, dispatcher.post(GRID_RULES, Map.of("gridCode", "03", "areaId", foreignArea), dispatcher.csrf()));
            expect(201, dispatcher.post(GRID_RULES, genericTail, dispatcher.csrf()));
            expect(409, dispatcher.post(GRID_RULES, genericTail, dispatcher.csrf()));
            expect(201, dispatcher.post(GRID_RULES, Map.of("brandCode", "sf", "gridCode", "03", "areaId", east), dispatcher.csrf()));
            var full = expect(201, dispatcher.post(GRID_RULES,
                    Map.of("gridCode", "755A-012-03", "areaId", west), dispatcher.csrf()));
            String fullPath = GRID_RULES + "/" + full.path("id").asText();
            assertEquals(3, expect(200, dispatcher.get(GRID_RULES)).path("total").asInt());
            assertEquals(0, expect(200, foreign.get(GRID_RULES)).path("total").asInt());
            expect(404, foreign.get(fullPath));
            expect(404, foreign.patch(fullPath, Map.of("active", false), foreign.csrf()));
            assertEquals(west, expect(200, dispatcher.get(fullPath)).path("areaId").asText());
            expect(201, dispatcher.post(RULES,
                    Map.of("street", "地址兜底路", "community", "海棠", "areaId", east), dispatcher.csrf()));

            var manifest = InboundBatchTests.manifest("GRID-MATCH", List.of(
                    Map.of("waybillNo", "GRID-EXACT", "brandCode", "SF", "street", "地址兜底路", "community", "海棠",
                            "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "755A-012-03"))),
                    Map.of("waybillNo", "GRID-TAIL", "brandCode", "SF",
                            "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "027B-012-03"))),
                    Map.of("waybillNo", "GRID-MISS", "brandCode", "SF", "street", "无匹配街", "community", "无匹配小区",
                            "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "755A-012-99"))),
                    Map.of("waybillNo", "GRID-GENERIC", "brandCode", "ZTO",
                            "brandPayload", Map.of("routingSegments", List.of("027B", "012", "03"))),
                    Map.of("waybillNo", "GRID-ADDRESS", "brandCode", "SF", "street", "地址兜底路", "community", "海 棠2期",
                            "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "755A-012-99"))),
                    Map.of("waybillNo", "GRID-DISABLED", "brandCode", "SF",
                            "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "755A-012-03")))));
            String batch = expect(201, dispatcher.post(InboundBatchTests.BATCHES, manifest, dispatcher.csrf())).path("id").asText();
            String scans = InboundBatchTests.BATCHES + "/" + batch + "/receipts";
            var csrf = operator.csrf();
            for (var expected : Map.of("GRID-EXACT", west, "GRID-TAIL", east, "GRID-GENERIC", west,
                    "GRID-ADDRESS", east).entrySet()) {
                var receipt = expect(201, operator.post(scans, Map.of("waybillNo", expected.getKey()), csrf, expected.getKey()));
                assertEquals("RECEIVED", receipt.path("status").asText());
                assertEquals(expected.getValue(), receipt.at("/area/id").asText());
                assertEquals(expected.getValue(), jdbc.sql("SELECT address_area_id FROM parcel WHERE waybill_no = :waybill")
                        .param("waybill", expected.getKey()).query(String.class).single());
            }
            var pending = expect(201, operator.post(scans, Map.of("waybillNo", "GRID-MISS"), csrf, "GRID-MISS"));
            assertEquals("PENDING_AREA", pending.path("status").asText());
            assertEquals("NO_EFFECTIVE_RULE", pending.path("pendingAreaReason").asText());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel WHERE waybill_no = 'GRID-MISS' AND address_area_id IS NULL
                      AND stage = 'IN_STATION' AND pending_area_reason = 'NO_EFFECTIVE_RULE'
                    """).query(Integer.class).single());

            long unit = expect(200, dispatcher.get("/auth/session")).path("unitId").asLong();
            String oldScope = cache.scope("areas:" + unit);
            assertTrue(REDIS.execInContainer("redis-cli", "--scan", "--pattern", oldScope + "grid-match:*")
                    .getStdout().contains(oldScope + "grid-match:"));
            assertEquals(false, expect(200, dispatcher.patch(fullPath, Map.of("active", false), dispatcher.csrf()))
                    .path("active").asBoolean());
            assertNotEquals(oldScope, cache.scope("areas:" + unit));
            var changed = expect(201, operator.post(scans, Map.of("waybillNo", "GRID-DISABLED"), csrf, "GRID-DISABLED"));
            assertEquals(east, changed.at("/area/id").asText());
            expect(200, dispatcher.patch(fullPath, Map.of("active", true), dispatcher.csrf()));
            expect(201, dispatcher.post(GRID_RULES, Map.of("brandCode", "SF", "gridCode", "755A-012-03", "areaId", east),
                    dispatcher.csrf()));
            assertEquals(new Match(new Area(Long.parseLong(east), "东片区"), null),
                    matcher.match(unit, "SF", "755A-012-03", null, null));
            assertEquals(new Match(new Area(Long.parseLong(west), "西片区"), null),
                    matcher.match(unit, "ZTO", "755A-012-03", null, null));
        }
    }

    @Test
    void rulesAreIsolatedAndRejectOperatorCsrfAndInvalidTargets() throws Exception {
        try (var dispatcher = new AuthHttpClient(port); var operator = new AuthHttpClient(port);
             var foreign = new AuthHttpClient(port)) {
            String unit = expect(200, dispatcher.login("dispatcher-zhou", UPDATED)).path("unitId").asText();
            expect(200, operator.login("operator-xu", UPDATED));
            expect(200, foreign.login("dispatcher-other", UPDATED));
            String east = areaId(dispatcher, 0);
            String foreignArea = areaId(foreign, 0);
            jdbc.sql("INSERT INTO delivery_area (network_id, code, name, active) VALUES (:unit, 'CLOSED', '已停用', FALSE)")
                    .param("unit", unit).update();
            String closed = jdbc.sql("SELECT id FROM delivery_area WHERE network_id = :unit AND code = 'CLOSED'")
                    .param("unit", unit).query(String.class).single();

            expect(403, operator.get(RULES));
            expect(403, operator.post(RULES, rule("权限测试", east), operator.csrf()));
            assertEquals("CSRF_INVALID", expect(403, dispatcher.post(RULES, rule("权限测试", east), null))
                    .path("code").asText());
            expect(400, dispatcher.post(RULES, rule("权限测试", closed), dispatcher.csrf()));
            expect(400, dispatcher.post(RULES, rule("权限测试", foreignArea), dispatcher.csrf()));
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM area_rule WHERE community = '权限测试'").query(Integer.class).single());

            String id = expect(201, dispatcher.post(RULES, rule("网点隔离", east), dispatcher.csrf())).path("id").asText();
            for (var rule : expect(200, foreign.get(RULES)).path("items")) {
                assertNotEquals(id, rule.path("id").asText());
            }
            expect(404, foreign.get(RULES + "/" + id));
            expect(404, foreign.patch(RULES + "/" + id, Map.of("areaId", foreignArea, "active", true), foreign.csrf()));
            expect(403, operator.patch(RULES + "/" + id, Map.of("areaId", east, "active", false), operator.csrf()));
            assertEquals(east, ruleArea(id));
        }
    }

    private static String areaId(AuthHttpClient client, int index) throws Exception {
        return expect(200, client.get("/staff/areas")).path("items").get(index).path("id").asText();
    }

    private String ruleArea(String ruleId) {
        return jdbc.sql("SELECT area_id FROM area_rule WHERE id = :id").param("id", ruleId).query(String.class).single();
    }

    private static Map<String, String> rule(String community, String areaId) {
        return Map.of("street", "后湖大道", "community", community, "areaId", areaId);
    }
}

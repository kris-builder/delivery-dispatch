package org.example.delivery;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.*;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo", "demo-showcase"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Test-Showcase-001")
class ShowcaseAccessTests {
    private static final String FIRST = "+8610000000101";
    private static final String SECOND = "+8610000000102";
    private static final String INBOX = "/recipient-auth/demo-inbox";
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    void clearChallenges() {
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
    }

    @Test
    void liveBatchStartsEmptyAndRetryDoesNotRecreateAgreements() throws Exception {
        try (var dispatcher = new AuthHttpClient(port); var operator = new AuthHttpClient(port)) {
            expect(200, dispatcher.login("dispatcher-zhou", "Test-Showcase-001"));
            expect(200, operator.login("operator-xu", "Test-Showcase-001"));
            String path = "/staff/inbound-batches/live";
            var request = Map.of("requestId", "012345678901");
            expect(403, operator.post(path, request, operator.csrf()));
            var batch = expect(201, dispatcher.post(path, request, dispatcher.csrf()));
            assertEquals(3, batch.path("expectedCount").asInt());
            assertEquals(0, batch.path("receivedCount").asInt(-1));
            String id = batch.path("id").asText();
            assertEquals(id, expect(200, dispatcher.post(path, request, dispatcher.csrf())).path("id").asText());
            assertEquals(3, jdbc.sql("""
                    SELECT COUNT(*) FROM inbound_expected e JOIN delivery_agreement a ON a.active_parcel_id=e.parcel_id
                    WHERE e.batch_id=:id AND a.method='HOME'
                    """).param("id", id).query(Integer.class).single());
            var lines = batch.path("expected");
            String receipts = "/staff/inbound-batches/" + id + "/receipts";
            for (int i=0; i<3; i++) {
                var input = Map.of("waybillNo", lines.get(i).path("waybillNo").asText());
                expect(201, operator.post(receipts, input, operator.csrf(), "live-" + i));
                if (i == 0) expect(200, operator.post(receipts, input, operator.csrf(), "live-duplicate"));
            }
            var progress = expect(200, dispatcher.get("/staff/inbound-batches/" + id));
            assertEquals(3, progress.path("receivedCount").asInt());
            assertEquals(2, progress.path("sortCreditCount").asInt());
            assertEquals(1, progress.path("pendingAreaCount").asInt());
            assertEquals("READY", progress.path("expected").get(0).path("progress").asText());
            assertEquals("PENDING_AREA", progress.path("expected").get(2).path("progress").asText());
            long area = jdbc.sql("SELECT address_area_id FROM parcel WHERE waybill_no=:bill")
                    .param("bill", lines.get(0).path("waybillNo").asText()).query(Long.class).single();
            try {
                jdbc.sql("UPDATE delivery_area SET active=FALSE WHERE id=:area").param("area", area).update();
                var blocked = expect(200, dispatcher.get("/staff/inbound-batches/" + id));
                assertEquals("IN_STATION", blocked.path("expected").get(0).path("progress").asText());
            } finally {
                jdbc.sql("UPDATE delivery_area SET active=TRUE WHERE id=:area").param("area", area).update();
            }
            long worker = jdbc.sql("""
                    SELECT authorized_worker_id FROM parcel_authorization a JOIN parcel p ON p.id=a.parcel_id
                    WHERE p.waybill_no=:bill
                    """).param("bill", lines.get(0).path("waybillNo").asText()).query(Long.class).single();
            try {
                jdbc.sql("UPDATE worker_profile SET active=FALSE WHERE id=:worker").param("worker", worker).update();
                var unavailable = expect(200, dispatcher.get("/staff/inbound-batches/" + id));
                assertEquals("IN_STATION", unavailable.path("expected").get(0).path("progress").asText());
            } finally {
                jdbc.sql("UPDATE worker_profile SET active=TRUE WHERE id=:worker").param("worker", worker).update();
            }
            assertNotEquals(id, expect(201, dispatcher.post(path, Map.of("requestId", "012345678902"),
                    dispatcher.csrf())).path("id").asText());
        }
    }

    @Test
    void onlyIssuingBrowserCanReadAndUseItsCurrentChallenge() throws Exception {
        try (var first = new AuthHttpClient(port); var second = new AuthHttpClient(port);
             var outsider = new AuthHttpClient(port)) {
            assertNotEquals(200, outsider.get("/recipient-auth/demo-otp").statusCode());
            String a = issue(first, FIRST);
            String b = issue(second, SECOND);
            expect(403, first.post(INBOX, Map.of("challengeId", a), null));
            expect(404, first.post(INBOX, Map.of("challengeId", b), first.csrf()));
            expect(404, second.post(INBOX, Map.of("challengeId", a), second.csrf()));
            String codeA = code(first, a);
            String codeB = code(second, b);
            expect(401, verify(outsider, FIRST, a, codeA));
            expect(401, verify(first, SECOND, a, codeA));
            String firstId = expect(200, verify(first, FIRST, a, codeA)).path("recipientId").asText();
            assertEquals(firstId, expect(200, first.get("/recipient-auth/session")).path("recipientId").asText());
            expect(204, first.post("/auth/logout", Map.of(), first.csrf()));
            expect(401, verify(first, FIRST, a, codeA));
            expect(404, first.post(INBOX, Map.of("challengeId", a), first.csrf()));

            jdbc.sql("UPDATE recipient_login_challenge SET expires_at = issued_at WHERE challenge_id = :id")
                    .param("id", b).update();
            expect(404, second.post(INBOX, Map.of("challengeId", b), second.csrf()));
            expect(401, verify(second, SECOND, b, codeB));
            String renewed = issue(second, SECOND);
            String secondId = expect(200, verify(second, SECOND, renewed, code(second, renewed))).path("recipientId").asText();
            assertEquals(secondId, expect(200, second.get("/recipient-auth/session")).path("recipientId").asText());
            assertNotEquals(firstId, secondId);

            String unknown = issue(outsider, "13900000000");
            expect(404, outsider.post(INBOX, Map.of("challengeId", unknown), outsider.csrf()));
        }
    }

    @Test
    void reachingAttemptLimitHidesTheBrowserDelivery() throws Exception {
        try (var browser = new AuthHttpClient(port)) {
            String challenge = issue(browser, FIRST);
            String correct = code(browser, challenge);
            String wrong = correct.equals("000000") ? "000001" : "000000";
            expect(429, browser.post("/recipient-auth/otp-challenges", Map.of("phone", FIRST), browser.csrf()));
            for (int attempt = 0; attempt < 5; attempt++) {
                expect(401, verify(browser, FIRST, challenge, wrong));
            }
            expect(404, browser.post(INBOX, Map.of("challengeId", challenge), browser.csrf()));
            expect(401, verify(browser, FIRST, challenge, correct));
        }
    }

    @Test
    void actuatorMetricsRequireDispatcherAndDocsAreOffByDefault() throws Exception {
        try (var anonymous = new AuthHttpClient(port); var operator = new AuthHttpClient(port);
             var dispatcher = new AuthHttpClient(port)) {
            expect(401, anonymous.get("/openapi"));
            for (String endpoint : new String[]{"/system/info", "/system/metrics", "/system/prometheus"}) {
                expect(401, anonymous.get(endpoint));
            }
            expect(200, operator.login("operator-xu", "Test-Showcase-001"));
            expect(403, operator.get("/system/metrics"));
            expect(403, operator.get("/system/prometheus"));
            expect(200, dispatcher.login("dispatcher-zhou", "Test-Showcase-001"));
            assertTrue(expect(200, dispatcher.get("/system/info")).isEmpty());
            expect(200, dispatcher.get("/system/metrics"));
        }
    }

    @Test
    void showcaseTransferDriverUsesConfiguredDemoPassword() throws Exception {
        try (var driver = new AuthHttpClient(port)) {
            expect(200, driver.login("demo-transfer-driver", "Test-Showcase-001"));
            expect(200, driver.get("/staff/transfer-driver/batches"));
        }
    }

    private String issue(AuthHttpClient browser, String phone) throws Exception {
        var response = expect(202, browser.post("/recipient-auth/otp-challenges", Map.of("phone", phone), browser.csrf()));
        assertFalse(response.has("code"));
        return response.path("challengeId").asText();
    }

    private String code(AuthHttpClient browser, String id) throws Exception {
        var response = browser.post(INBOX, Map.of("challengeId", id), browser.csrf());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return expect(200, response).path("code").asText();
    }

    private java.net.http.HttpResponse<String> verify(AuthHttpClient browser, String phone, String id, String code)
            throws Exception {
        return browser.post("/recipient-auth/login", Map.of("phone", phone, "challengeId", id, "code", code), browser.csrf());
    }
}

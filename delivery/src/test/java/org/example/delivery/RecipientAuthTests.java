package org.example.delivery;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.*;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"recipient-demo", "identity-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "delivery.recipient.session-timeout=3s",
                "delivery.ecommerce-webhook.secret=Test-Webhook-Secret",
                "delivery.ecommerce-webhook.network-code=JIANGAN-DEMO"})
class RecipientAuthTests {
    private static final String PHONE = "+8610000000101";
    private static final String OTHER = "+8610000000102";
    private static final String CHALLENGE = "/recipient-auth/otp-challenges";
    private static final String LOGIN = "/recipient-auth/login";
    private static final String SESSION = "/recipient-auth/session";
    private static final String PARCELS = "/me/parcels";

    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @BeforeEach
    void clearChallenges() {
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
        jdbc.sql("UPDATE recipient_account SET verified_at = NULL").update();
    }

    @Test
    @Sql("/recipient-tracking-fixtures.sql")
    void trackingScopesEveryReadToTheVerifiedPhoneAndShowsOnlyPublicFacts() throws Exception {
        long mine = parcelId("IDENTITY01-A");
        long other = parcelId("IDENTITY01-B");
        long expected = parcelId("IDENTITY01-EXPECTED");
        try (var browser = new AuthHttpClient(port); var employee = new AuthHttpClient(port)) {
            expect(200, employee.login("operator-xu", EmployeeSessionTests.TEMP));
            expect(200, employee.post("/employee-auth/password-changes",
                    Map.of("temporaryPassword", EmployeeSessionTests.TEMP, "newPassword", EmployeeSessionTests.UPDATED),
                    employee.csrf()));
            expect(200, employee.get("/staff/areas"));
            expect(401, browser.get(PARCELS));
            expect(200, login(browser, PHONE, issue(browser, PHONE), readOtp(PHONE)));
            var firstPage = expect(200, browser.get(PARCELS + "?pageSize=1&phone=10000000102&recipientId=2"));
            assertEquals(2, firstPage.path("total").asInt());
            assertEquals(1, firstPage.path("items").size());
            assertEquals("IDENTITY01-A", firstPage.at("/items/0/waybillNo").asText());
            var secondPage = expect(200, browser.get(PARCELS + "?page=2&pageSize=1"));
            assertEquals("IDENTITY01-LOCAL", secondPage.at("/items/0/waybillNo").asText());
            assertEquals("DELIVERED_TO_RECIPIENT", secondPage.at("/items/0/latestEvent/eventType").asText());

            var detail = expect(200, browser.get(PARCELS + "/" + mine));
            var timeline = detail.path("timeline");
            assertEquals(List.of("INBOUND_RECEIVED", "COURIER_PICKED_UP", "DELIVERY_FAILED", "STATION_RETURN_RECEIVED"),
                    java.util.stream.StreamSupport.stream(timeline.spliterator(), false)
                            .map(event -> event.path("eventType").asText()).toList());
            assertEquals("未妥投/返站中", timeline.get(2).path("label").asText());
            assertEquals("2026-11-30T23:59:59+08:00", timeline.get(0).path("occurredAt").asText());
            assertEquals("2026-12-01T00:00:00+08:00", timeline.get(1).path("occurredAt").asText());
            assertFalse(detail.toString().contains("fixture internal name"));
            assertEquals("合成敏感地址", detail.path("address").asText());
            assertFalse(timeline.toString().contains("合成敏感地址"));
            assertFalse(detail.toString().contains("actorEmployeeId"));
            assertFalse(detail.toString().contains(PHONE));

            var inaccessible = browser.get(PARCELS + "/" + other);
            var missing = browser.get(PARCELS + "/" + Long.MAX_VALUE);
            assertEquals("RESOURCE_NOT_FOUND", expect(404, inaccessible).path("code").asText());
            expect(404, missing);
            assertEquals("application/problem+json", inaccessible.headers().firstValue("Content-Type").orElseThrow());
            assertNotEquals(inaccessible.headers().firstValue("X-Request-Id").orElseThrow(),
                    missing.headers().firstValue("X-Request-Id").orElseThrow());
            assertEquals(missing.body(), inaccessible.body());
            assertEquals(missing.body(), browser.get(PARCELS + "/" + expected).body());

            assertEquals("FORBIDDEN", expect(403, employee.get(PARCELS)).path("code").asText());
            assertEquals("FORBIDDEN", expect(403, employee.get(PARCELS + "/" + mine)).path("code").asText());
            assertEquals("FORBIDDEN", expect(403, browser.get("/staff/areas")).path("code").asText());
            assertPreferenceScopesWrites(browser, employee, mine, other);
            assertEquals(204, browser.post("/auth/logout", Map.of(), browser.csrf()).statusCode());
            expect(401, browser.get(PARCELS));
            expect(401, browser.get(PARCELS + "/" + mine));
        }
    }

    @Test
    void trackingShowsOnlyEffectiveInboundReceiptsAndPreservesLegacyVisibility() throws Exception {
        String waybill = "IDENTITY02-EXPECTED";
        String legacyWaybill = "IDENTITY02-LEGACY";
        jdbc.sql("""
                INSERT INTO employee_account (unit_id,login_name,password_hash,role_code,must_change_password)
                SELECT id,'dispatcher-identity02',:password,'NETWORK_DISPATCHER',FALSE
                FROM org_unit WHERE code='JIANGAN-DEMO'
                UNION ALL
                SELECT id,'operator-identity02',:password,'NETWORK_OPERATOR',FALSE
                FROM org_unit WHERE code='JIANGAN-DEMO'
                """).param("password", passwords.encode(EmployeeSessionTests.UPDATED)).update();
        try (var recipient = new AuthHttpClient(port); var webhook = HttpClient.newHttpClient();
             var dispatcher = InboundBatchTests.login(port, "dispatcher-identity02");
             var operator = InboundBatchTests.login(port, "operator-identity02")) {
            String batches = InboundBatchTests.BATCHES;
            String batch = expect(201, dispatcher.post(batches, InboundBatchTests.manifest("IDENTITY02", List.of(
                    Map.of("waybillNo", waybill, "recipientPhone", OTHER),
                    Map.of("waybillNo", legacyWaybill, "recipientPhone", OTHER))), dispatcher.csrf())).path("id").asText();
            long parcel = parcelId(waybill);
            expect(200, login(recipient, OTHER, issue(recipient, OTHER), readOtp(OTHER)));
            var before = expect(200, recipient.get(PARCELS));
            String detailPath = PARCELS + "/" + parcel;
            var hidden = recipient.get(detailPath);
            expect(404, hidden);

            expect(200, CourierPickupHttpTests.sendIntercept(port, webhook,
                    """
                    {"waybillNo":"IDENTITY02-EXPECTED","kind":"INTERCEPT_REFUND"}
                    """, "recipient-expected-refund", true));
            expect(200, CourierPickupHttpTests.sendIntercept(port, webhook,
                    """
                    {"waybillNo":"IDENTITY02-EXPECTED","kind":"REROUTE_REQUEST","newAddress":"合成改址"}
                    """, "recipient-expected-reroute", true));
            assertEquals(List.of("INTERCEPT_REFUND", "REROUTE_REQUEST"), jdbc.sql("""
                    SELECT e.event_type
                    FROM parcel p JOIN parcel_event e ON e.parcel_id=p.id
                    JOIN operation_receipt o ON o.id=e.operation_receipt_id AND o.actor_type='WEBHOOK'
                    JOIN exception_action a ON a.event_id=e.id AND a.action_type='WEBHOOK_RECEIVED'
                    JOIN parcel_exception x ON x.id=a.exception_id AND x.kind=e.event_type AND x.status='OPEN'
                    WHERE p.id=:parcel AND p.stage='EXPECTED' ORDER BY e.event_type
                    """).param("parcel", parcel).query(String.class).list());
            assertEquals(before, expect(200, recipient.get(PARCELS)));
            var stillHidden = recipient.get(detailPath);
            expect(404, stillHidden);
            assertEquals(hidden.body(), stillHidden.body());

            var inbound = expect(201, operator.post(batches + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                    operator.csrf(), "recipient-expected-inbound"));
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id=:parcel")
                    .param("parcel", parcel).query(String.class).single());
            var after = expect(200, recipient.get(PARCELS));
            assertEquals(before.path("total").asInt() + 1, after.path("total").asInt());
            assertEquals(waybill, after.at("/items/0/waybillNo").asText());
            var timeline = expect(200, recipient.get(detailPath)).path("timeline");
            assertEquals(1, timeline.size());
            assertEquals("INBOUND_RECEIVED", timeline.get(0).path("eventType").asText());

            // A pre-existing non-public fulfillment event still qualifies a parcel for tracking.
            long legacyParcel = parcelId(legacyWaybill);
            assertEquals(1, jdbc.sql("""
                    INSERT INTO parcel_event (parcel_id,event_type,actor_employee_id,actor_unit_id,
                                              operation_receipt_id,occurred_at,details)
                    SELECT :legacy,'INTERNAL_ONLY',actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,'{}'
                    FROM parcel_event WHERE parcel_id=:parcel AND event_type='INBOUND_RECEIVED'
                    """).param("legacy", legacyParcel).param("parcel", parcel).update());
            var withLegacy = expect(200, recipient.get(PARCELS));
            assertEquals(after.path("total").asInt() + 1, withLegacy.path("total").asInt());
            assertTrue(withLegacy.path("items").valueStream()
                    .anyMatch(item -> legacyWaybill.equals(item.path("waybillNo").asText())));
            assertEquals(0, expect(200, recipient.get(PARCELS + "/" + legacyParcel)).path("timeline").size());

            String receipt = inbound.path("receiptId").asText();
            expect(200, dispatcher.post("/staff/inbound-receipts/" + receipt + "/voids",
                    Map.of("reason", "误录运单号", "expectedVersion", inbound.path("parcelVersion").asText()),
                    dispatcher.csrf(), "recipient-void-inbound"));
            assertEquals(hidden.body(), recipient.get(detailPath).body());
            assertEquals(withLegacy.path("total").asInt() - 1, expect(200, recipient.get(PARCELS)).path("total").asInt());
            expect(201, operator.post(batches + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                    operator.csrf(), "recipient-received-after-void"));
            var currentTimeline = expect(200, recipient.get(detailPath)).path("timeline");
            assertEquals(1, currentTimeline.size());
            assertEquals("INBOUND_RECEIVED", currentTimeline.get(0).path("eventType").asText());
        }
    }

    private long parcelId(String waybill) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :waybill")
                .param("waybill", waybill).query(Long.class).single();
    }

    @Test
    void recipientLogsInWithSimulatedCodeAndGetsASeparateSession() throws Exception {
        try (var browser = new AuthHttpClient(port); var employee = new AuthHttpClient(port)) {
            browser.csrf();
            String anonymous = browser.sessionId();
            var sent = expect(202, browser.post(CHALLENGE, Map.of("phone", " 10000000101 "), browser.csrf()));
            assertTrue(sent.path("expiresAt").asText().endsWith("+08:00"));
            assertFalse(sent.has("code"));
            long recipient = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                    .param("phone", PHONE).query(Long.class).single();
            String otp = Files.readString(inbox.resolve(recipient + ".txt")).strip();
            assertTrue(otp.matches("[0-9]{6}"));
            var signedIn = expect(200, browser.post(LOGIN, Map.of("phone", PHONE,
                    "challengeId", sent.path("challengeId").asText(), "code", otp), browser.csrf()));
            assertEquals("RECIPIENT", signedIn.path("type").asText());
            assertEquals(Long.toString(recipient), signedIn.path("recipientId").asText());
            assertFalse(signedIn.has("role"));
            assertFalse(signedIn.has("unitId"));
            assertNotEquals(anonymous, browser.sessionId());
            assertEquals(signedIn, expect(200, browser.get("/auth/session")));
            assertEquals(signedIn, expect(200, browser.get(SESSION)));
            expect(403, browser.get("/staff/areas"));
            expect(200, employee.login("dispatcher-zhou", EmployeeSessionTests.TEMP));
            expect(403, employee.get(SESSION));
            assertEquals(204, browser.post("/auth/logout", Map.of(), browser.csrf()).statusCode());
            expect(401, browser.get(SESSION));
            LocalDateTime verified = jdbc.sql("SELECT verified_at FROM recipient_account WHERE id = :id")
                    .param("id", recipient).query(LocalDateTime.class).single();
            var expiresAt = OffsetDateTime.parse(sent.path("expiresAt").asText()).toLocalDateTime();
            assertFalse(verified.isBefore(expiresAt.minusMinutes(5)));
            assertTrue(verified.isBefore(expiresAt));
        }
    }

    @Test
    void employeeWithValidCsrfCannotIssueOrUseRecipientOtp() throws Exception {
        try (var employee = new AuthHttpClient(port); var recipient = new AuthHttpClient(port)) {
            expect(200, employee.login("dispatcher-other", EmployeeSessionTests.TEMP));
            var passwordChange = Map.of("temporaryPassword", EmployeeSessionTests.TEMP,
                    "newPassword", EmployeeSessionTests.UPDATED);
            expect(200, employee.post("/employee-auth/password-changes", passwordChange, employee.csrf()));
            var employeeSession = expect(200, employee.get("/auth/session"));
            assertEquals("EMPLOYEE", employeeSession.path("type").asText());
            assertFalse(employeeSession.path("mustChangePassword").asBoolean());
            String employeeSessionId = employee.sessionId();

            var deniedChallenge = expect(403, employee.post(CHALLENGE, Map.of("phone", PHONE), employee.csrf()));
            assertEquals("FORBIDDEN", deniedChallenge.path("code").asText());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM recipient_login_challenge").query(Integer.class).single());

            String challenge = issue(recipient, PHONE);
            var deniedLogin = expect(403, login(employee, PHONE, challenge, readOtp(PHONE)));
            assertEquals("FORBIDDEN", deniedLogin.path("code").asText());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM recipient_login_challenge
                    WHERE challenge_id = :id AND attempts = 0 AND consumed_at IS NULL
                    """).param("id", challenge).query(Integer.class).single());
            assertEquals(employeeSessionId, employee.sessionId());
            assertEquals(employeeSession, expect(200, employee.get("/auth/session")));
        }
    }

    @Test
    void wrongCodesUseUpAttemptsButCrossPhoneRequestsCannotAuthenticate() throws Exception {
        try (var browser = new AuthHttpClient(port)) {
            String challenge = issue(browser, PHONE);
            String code = readOtp(PHONE);
            String incorrect = code.equals("123456") ? "654321" : "123456";
            issue(browser, OTHER);
            String invalid = expect(401, login(browser, OTHER, challenge, code)).path("code").asText();
            assertEquals("INVALID_OTP", invalid);
            for (int attempt = 0; attempt < 5; attempt++) {
                expect(401, login(browser, PHONE, challenge, incorrect));
            }
            expect(401, login(browser, PHONE, challenge, code));
            expect(401, browser.get(SESSION));
            assertEquals(5, jdbc.sql("SELECT attempts FROM recipient_login_challenge WHERE challenge_id = :id")
                    .param("id", challenge).query(Integer.class).single());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM recipient_account WHERE verified_at IS NOT NULL").query(Integer.class).single());
        }
    }

    @Test
    void challengeSendingHasSameContractAndCooldownForKnownAndUnknownPhones() throws Exception {
        try (var browser = new AuthHttpClient(port)) {
            String unknown = "+8610000000199";
            for (String phone : List.of(PHONE, unknown)) {
                var payload = Map.of("phone", phone);
                assertEquals("CSRF_INVALID", expect(403, browser.post(CHALLENGE, payload, null)).path("code").asText());
                var accepted = expect(202, browser.post(CHALLENGE, payload, browser.csrf()));
                assertEquals(2, accepted.size());
                assertTrue(accepted.hasNonNull("challengeId"));
                assertTrue(accepted.hasNonNull("expiresAt"));
                assertEquals("RATE_LIMITED", expect(429, browser.post(CHALLENGE, payload, browser.csrf())).path("code").asText());
            }
            expect(401, browser.get(SESSION));
            assertEquals(2, jdbc.sql("SELECT COUNT(*) FROM recipient_account").query(Integer.class).single());
        }
    }

    @Test
    void expiredChallengeCannotEstablishSession() throws Exception {
        try (var browser = new AuthHttpClient(port)) {
            String challenge = issue(browser, PHONE);
            String code = readOtp(PHONE);
            jdbc.sql("UPDATE recipient_login_challenge SET expires_at = '2026-01-01 00:00:00' WHERE challenge_id = :id")
                    .param("id", challenge).update();
            expect(401, login(browser, PHONE, challenge, code));
            expect(401, browser.get(SESSION));
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM recipient_account WHERE verified_at IS NOT NULL").query(Integer.class).single());
        }
    }

    @Test
    void concurrentUseOfOneCodeEstablishesOnlyOneSession() throws Exception {
        try (var first = new AuthHttpClient(port); var second = new AuthHttpClient(port);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String challenge = issue(first, PHONE);
            String code = readOtp(PHONE);
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> { start.await(); return login(first, PHONE, challenge, code).statusCode(); });
            var b = pool.submit(() -> { start.await(); return login(second, PHONE, challenge, code).statusCode(); });
            start.countDown();
            int firstStatus = a.get();
            int secondStatus = b.get();
            assertEquals(List.of(200, 401), java.util.stream.Stream.of(firstStatus, secondStatus).sorted().toList());
            try (var replay = new AuthHttpClient(port)) {
                expect(401, login(replay, PHONE, challenge, code));
                expect(401, replay.get(SESSION));
            }
            assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM recipient_login_challenge WHERE consumed_at IS NOT NULL")
                    .query(Integer.class).single());
        }
    }

    @Test
    void idleRecipientSessionExpiresAndCannotSwitchToEmployeeWhileActive() throws Exception {
        try (var browser = new AuthHttpClient(port)) {
            String challenge = issue(browser, OTHER);
            expect(200, login(browser, OTHER, challenge, readOtp(OTHER)));
            expect(403, browser.login("dispatcher-zhou", EmployeeSessionTests.TEMP));
            expect(200, browser.get(SESSION));
            Thread.sleep(Duration.ofMillis(3500));
            expect(401, browser.get(SESSION));
        }
    }

    @Test
    void demoSenderNeverDeliversToAnUnlistedAccount() throws Exception {
        String unlisted = "+8610000000133";
        jdbc.sql("INSERT INTO recipient_account (normalized_phone) VALUES (:phone)").param("phone", unlisted).update();
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", unlisted).query(Long.class).single();
        try (var browser = new AuthHttpClient(port)) {
            String challenge = issue(browser, unlisted);
            assertFalse(Files.exists(inbox.resolve(id + ".txt")));
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM recipient_login_challenge WHERE challenge_id = :id AND recipient_id IS NOT NULL")
                    .param("id", challenge).query(Integer.class).single());
        } finally {
            jdbc.sql("DELETE FROM recipient_login_challenge WHERE recipient_id = :id").param("id", id).update();
            jdbc.sql("DELETE FROM recipient_account WHERE id = :id").param("id", id).update();
        }
    }

    @Test
    void failedDemoDeliveryDoesNotUseThePhoneCooldown() throws Exception {
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", PHONE).query(Long.class).single();
        Path destination = inbox.resolve(id + ".txt");
        Files.deleteIfExists(destination);
        Files.createDirectory(destination);
        try (var browser = new AuthHttpClient(port)) {
            try {
                expect(503, browser.post(CHALLENGE, Map.of("phone", PHONE), browser.csrf()));
            } finally {
                Files.delete(destination);
            }
            assertFalse(issue(browser, PHONE).isBlank());
            assertTrue(Files.isRegularFile(destination));
        }
    }

    private void assertPreferenceScopesWrites(AuthHttpClient recipient, AuthHttpClient employee, long mine, long other)
            throws Exception {
        var path = "/recipient/preferences";
        var own = Map.of("parcelId", Long.toString(mine), "homeOnly", true);
        try (var anonymous = new AuthHttpClient(port)) {
            expect(401, anonymous.put(path, own, anonymous.csrf()));
        }
        expect(403, employee.put(path, own, employee.csrf()));
        expect(403, recipient.put(path, own, null));
        var forbidden = recipient.put(path, Map.of("parcelId", Long.toString(other), "homeOnly", true), recipient.csrf());
        var missing = recipient.put(path, Map.of("parcelId", Long.toString(Long.MAX_VALUE), "homeOnly", true), recipient.csrf());
        expect(404, missing);
        assertEquals("RESOURCE_NOT_FOUND", expect(404, forbidden).path("code").asText());
        assertEquals(missing.body(), forbidden.body());
        assertTrue(expect(200, recipient.put(path, own, recipient.csrf())).path("homeOnly").asBoolean());
        assertTrue(expect(200, recipient.get(PARCELS + "/" + mine)).path("homeOnly").asBoolean());
        assertFalse(expect(200, recipient.put(path, Map.of("parcelId", Long.toString(mine), "homeOnly", false),
                recipient.csrf())).path("homeOnly").asBoolean());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE preference_home_only").query(Integer.class).single());
    }

    private String issue(AuthHttpClient browser, String phone) throws Exception {
        return expect(202, browser.post(CHALLENGE, Map.of("phone", phone), browser.csrf())).path("challengeId").asText();
    }

    private String readOtp(String phone) throws Exception {
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", phone).query(Long.class).single();
        return Files.readString(inbox.resolve(id + ".txt")).strip();
    }

    private java.net.http.HttpResponse<String> login(AuthHttpClient browser, String phone, String id, String otp) throws Exception {
        return browser.post(LOGIN, Map.of("phone", phone, "challengeId", id, "code", otp), browser.csrf());
    }
}

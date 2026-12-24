package org.example.delivery;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end real MySQL 8.4.13 + filesystem tests for Batch 3 (A2 Delivery Proof Management):
 * - Real multipart upload with magic-byte & size validation
 * - Cross-parcel & cross-network & cross-recipient ownership enforcement (preserving anti-enumeration 404)
 * - Staff & recipient authenticated download with safe headers
 * - Expiration (410 PROOF_EXPIRED), revocation (410 PROOF_REVOKED), and physical file purge
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.proof.max-bytes=2048",
        "delivery.proof.retention-days=30",
        "spring.servlet.multipart.max-file-size=4KB",
        "spring.servlet.multipart.max-request-size=8KB",
        "delivery.rocketmq.enabled=false"
})
class DeliveryProofHttpTests {
    @TempDir
    static Path proofRoot;
    @TempDir
    static Path demoInboxDir;

    private static final byte[] MINIMAL_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    @DynamicPropertySource
    static void storageProps(DynamicPropertyRegistry registry) {
        registry.add("delivery.proof-root", () -> proofRoot.toAbsolutePath().toString());
        registry.add("delivery.recipient.demo-inbox", () -> demoInboxDir.toAbsolutePath().toString());
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired ObjectMapper json;

    @Test
    void fullProofUploadOwnershipDownloadExpiryAndPurgeLifecycle() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("operator-xu");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courierA = createCourier(network, "prf-ca-" + shortId());
        var courierB = createCourier(network, "prf-cb-" + shortId());
        String waybillA = "PA-" + shortId();
        String waybillB = "PB-" + shortId();
        long parcelA = outForDelivery(network, courierA.workerId(), waybillA, "+8610000000101");
        long parcelB = outForDelivery(network, courierB.workerId(), waybillB, "+8610000000102");

        try (var clientA = loginCourier(courierA.loginName());
             var clientB = loginCourier(courierB.loginName());
             var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu");
             var ownerRecipient = loginRecipient("+8610000000101");
             var foreignRecipient = loginRecipient("+8610000000102")) {

            // Reject forged HTML disguised as JPEG.
            var forged = uploadMultipart(clientA, "/staff/parcels/" + parcelA + "/proof",
                    "fake.jpg", "image/jpeg", "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8));
            assertEquals(400, forged.statusCode());
            assertEquals("UNSUPPORTED_PROOF_TYPE", json.readTree(forged.body()).path("code").asText());

            // Reject oversized payload (> 2048 bytes service limit -> 413).
            byte[] oversized = new byte[3000];
            System.arraycopy(MINIMAL_PNG, 0, oversized, 0, MINIMAL_PNG.length);
            var tooLarge = uploadMultipart(clientA, "/staff/parcels/" + parcelA + "/proof",
                    "big.png", "image/png", oversized);
            assertEquals(413, tooLarge.statusCode());
            assertEquals("PROOF_TOO_LARGE", json.readTree(tooLarge.body()).path("code").asText());

            // Reject payload exceeding Spring servlet multipart limit (> 4KB -> 413 PROOF_TOO_LARGE, never 403).
            byte[] overSpringLimit = new byte[6000];
            System.arraycopy(MINIMAL_PNG, 0, overSpringLimit, 0, MINIMAL_PNG.length);
            var springTooLarge = uploadMultipart(clientA, "/staff/parcels/" + parcelA + "/proof",
                    "huge.png", "image/png", overSpringLimit);
            assertEquals(413, springTooLarge.statusCode(), springTooLarge.body());
            assertEquals("PROOF_TOO_LARGE", json.readTree(springTooLarge.body()).path("code").asText());

            // Unrelated courier cannot upload proof for parcelA.
            var stolenUpload = uploadMultipart(clientB, "/staff/parcels/" + parcelA + "/proof",
                    "stolen.png", "image/png", MINIMAL_PNG);
            assertEquals(404, stolenUpload.statusCode());

            // Valid PNG upload by owning courier succeeds and writes inside isolated parcel folder.
            var uploadResp = uploadMultipart(clientA, "/staff/parcels/" + parcelA + "/proof",
                    "signoff.png", "image/png", MINIMAL_PNG);
            assertEquals(200, uploadResp.statusCode(), uploadResp.body());
            var uploaded = json.readTree(uploadResp.body());
            String objectKey = uploaded.path("objectKey").asText();
            assertEquals("image/png", uploaded.path("contentType").asText());
            assertEquals(MINIMAL_PNG.length, uploaded.path("sizeBytes").asLong());
            assertTrue(uploaded.path("expiresAt").asText().endsWith("+08:00"));
            Path storedFile = proofRoot.resolve(Long.toString(parcelA)).resolve(objectKey);
            assertTrue(Files.isRegularFile(storedFile));

            // Courier B cannot attach Courier A's proof key to Parcel B.
            var crossAttach = clientB.post("/staff/parcels/" + parcelB + "/delivery-results",
                    Map.of("signType", "SELF", "proofUrl", objectKey), clientB.csrf(), "cross-attach-" + waybillB);
            assertEquals(400, crossAttach.statusCode());
            assertEquals("INVALID_PROOF_OWNER", json.readTree(crossAttach.body()).path("code").asText());

            // Courier A delivers Parcel A with the uploaded proof key.
            expect(200, clientA.post("/staff/parcels/" + parcelA + "/delivery-results",
                    Map.of("signType", "SELF", "proofUrl", objectKey), clientA.csrf(), "del-proof-" + waybillA));

            // Staff single & batch route-estimate expose staff proof download URL; staff can download inline or attachment.
            var staffEstimate = expect(200, dispatcher.get("/staff/parcels/" + parcelA + "/route-estimate"));
            assertEquals("/api/v1/staff/parcels/" + parcelA + "/proof",
                    staffEstimate.path("actualDelivery").path("proofUrl").asText());
            var batchEstimate = expect(200, dispatcher.post("/staff/route-estimates:batch",
                    Map.of("parcelIds", java.util.List.of(Long.toString(parcelA))), dispatcher.csrf()));
            assertEquals("/api/v1/staff/parcels/" + parcelA + "/proof",
                    batchEstimate.path("items").path(Long.toString(parcelA)).path("actualDelivery").path("proofUrl").asText());
            var staffDownload = getBytes(dispatcher, "/staff/parcels/" + parcelA + "/proof");
            assertEquals(200, staffDownload.statusCode());
            assertEquals("image/png", staffDownload.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("nosniff", staffDownload.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals("default-src 'none'", staffDownload.headers().firstValue("Content-Security-Policy").orElseThrow());
            assertTrue(staffDownload.headers().firstValue("Content-Disposition").orElseThrow().startsWith("inline;"));
            assertArrayEquals(MINIMAL_PNG, staffDownload.body());

            var staffAttachment = getBytes(dispatcher, "/staff/parcels/" + parcelA + "/proof?download=true");
            assertEquals(200, staffAttachment.statusCode());
            assertTrue(staffAttachment.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment;"));

            // Delivering courier can download own delivered proof, unrelated courier cannot.
            assertEquals(200, getBytes(clientA, "/staff/parcels/" + parcelA + "/proof").statusCode());
            assertEquals(404, getBytes(clientB, "/staff/parcels/" + parcelA + "/proof").statusCode());

            // Owning recipient sees link and downloads exact bytes; foreign recipient gets identical 404.
            var recipientDetail = expect(200, ownerRecipient.get("/me/parcels/" + parcelA));
            assertEquals("/api/v1/me/parcels/" + parcelA + "/proof",
                    recipientDetail.path("actualDelivery").path("proofUrl").asText());
            var recipientDownload = getBytes(ownerRecipient, "/me/parcels/" + parcelA + "/proof");
            assertEquals(200, recipientDownload.statusCode());
            assertEquals("image/png", recipientDownload.headers().firstValue("Content-Type").orElseThrow());
            assertArrayEquals(MINIMAL_PNG, recipientDownload.body());
            assertEquals(404, getBytes(foreignRecipient, "/me/parcels/" + parcelA + "/proof").statusCode());

            // Expire the proof -> both staff & owning recipient get 410 PROOF_EXPIRED; foreign recipient stays 404.
            jdbc.sql("UPDATE delivery_proof SET expires_at = :past WHERE parcel_id = :p AND object_key = :k")
                    .param("past", BeijingTime.now().minusMinutes(5)).param("p", parcelA).param("k", objectKey).update();
            var expiredStaff = getBytes(dispatcher, "/staff/parcels/" + parcelA + "/proof");
            assertEquals(410, expiredStaff.statusCode());
            assertEquals("PROOF_EXPIRED", json.readTree(expiredStaff.body()).path("code").asText());
            var expiredRecipient = getBytes(ownerRecipient, "/me/parcels/" + parcelA + "/proof");
            assertEquals(410, expiredRecipient.statusCode());
            assertEquals("PROOF_EXPIRED", json.readTree(expiredRecipient.body()).path("code").asText());
            assertEquals(404, getBytes(foreignRecipient, "/me/parcels/" + parcelA + "/proof").statusCode());

            // Non-dispatcher cannot purge; dispatcher purges expired proof file from disk and marks purged_at.
            expect(403, operator.post("/staff/proofs/purge-expired", Map.of(), operator.csrf()));
            var purged = expect(200, dispatcher.post("/staff/proofs/purge-expired", Map.of(), dispatcher.csrf()));
            assertTrue(purged.path("deletedFilesCount").asInt() >= 1);
            assertFalse(Files.exists(storedFile));
            // Second purge skips already-purged rows (no 500-row starvation).
            var secondPurge = expect(200, dispatcher.post("/staff/proofs/purge-expired", Map.of(), dispatcher.csrf()));
            assertEquals(0, secondPurge.path("checkedCount").asInt());
            assertEquals(0, secondPurge.path("deletedFilesCount").asInt());
        }
    }

    @Test
    void rejectsAttachingRevokedProofAndEnforcesCrossNetworkStaffIsolation() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long otherNetwork = insert(jdbc.sql("""
                INSERT INTO org_unit (code, name, kind, timezone)
                VALUES (:code, '跨网点凭证测试', 'NETWORK', 'Asia/Shanghai')
                """).param("code", "PN-" + shortId()));
        String foreignLogin = "prf-foreign-" + shortId();
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, status, must_change_password)
                VALUES (:u, :login, :hash, 'NETWORK_DISPATCHER', 'ACTIVE', FALSE)
                """).param("u", otherNetwork).param("login", foreignLogin)
                .param("hash", passwords.encode("Proof-Pass-001")).update();

        var courier = createCourier(network, "iso-p-" + shortId());
        String waybill = "ISP-" + shortId();
        long parcelId = outForDelivery(network, courier.workerId(), waybill, "+8610000000101");

        try (var courierClient = loginCourier(courier.loginName());
             var dispatcher = login(port, "dispatcher-zhou");
             var foreignDispatcher = loginCourier(foreignLogin)) {
            var uploaded = uploadMultipart(courierClient, "/staff/parcels/" + parcelId + "/proof",
                    "pre.png", "image/png", MINIMAL_PNG);
            assertEquals(200, uploaded.statusCode());
            String objectKey = json.readTree(uploaded.body()).path("objectKey").asText();

            // Foreign network dispatcher cannot revoke or download.
            expect(404, foreignDispatcher.post("/staff/parcels/" + parcelId + "/proof/revoke",
                    Map.of(), foreignDispatcher.csrf()));
            assertEquals(404, getBytes(foreignDispatcher, "/staff/parcels/" + parcelId + "/proof").statusCode());

            // Owning dispatcher revokes proof BEFORE delivery -> attaching it must fail with 409 PROOF_EXPIRED.
            assertEquals(1, expect(200, dispatcher.post("/staff/parcels/" + parcelId + "/proof/revoke",
                    Map.of(), dispatcher.csrf())).path("revokedCount").asInt());
            var attachRevoked = courierClient.post("/staff/parcels/" + parcelId + "/delivery-results",
                    Map.of("signType", "SELF", "proofUrl", objectKey), courierClient.csrf(), "att-rev-" + waybill);
            assertEquals(409, attachRevoked.statusCode());
            assertEquals("PROOF_EXPIRED", json.readTree(attachRevoked.body()).path("code").asText());
        }
    }

    @Test
    void dispatcherRevocationDeletesPhysicalFileAndReturns410Revoked() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("operator-xu");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "rev-c-" + shortId());
        String waybill = "REV-" + shortId();
        long parcelId = outForDelivery(network, courier.workerId(), waybill, "+8610000000101");

        try (var courierClient = loginCourier(courier.loginName());
             var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu");
             var recipient = loginRecipient("+8610000000101")) {
            var uploadResp = uploadMultipart(courierClient, "/staff/parcels/" + parcelId + "/proof",
                    "rev.png", "image/png", MINIMAL_PNG);
            assertEquals(200, uploadResp.statusCode());
            String objectKey = json.readTree(uploadResp.body()).path("objectKey").asText();
            Path storedFile = proofRoot.resolve(Long.toString(parcelId)).resolve(objectKey);
            assertTrue(Files.exists(storedFile));

            expect(200, courierClient.post("/staff/parcels/" + parcelId + "/delivery-results",
                    Map.of("signType", "FAMILY", "proofUrl", objectKey), courierClient.csrf(), "rev-del-" + waybill));

            expect(403, operator.post("/staff/parcels/" + parcelId + "/proof/revoke", Map.of(), operator.csrf()));
            var revoked = expect(200, dispatcher.post("/staff/parcels/" + parcelId + "/proof/revoke", Map.of(), dispatcher.csrf()));
            assertEquals(1, revoked.path("revokedCount").asInt());
            assertFalse(Files.exists(storedFile));

            var staffResp = getBytes(dispatcher, "/staff/parcels/" + parcelId + "/proof");
            assertEquals(410, staffResp.statusCode());
            assertEquals("PROOF_REVOKED", json.readTree(staffResp.body()).path("code").asText());
            var recipientResp = getBytes(recipient, "/me/parcels/" + parcelId + "/proof");
            assertEquals(410, recipientResp.statusCode());
            assertEquals("PROOF_REVOKED", json.readTree(recipientResp.body()).path("code").asText());
        }
    }

    private HttpResponse<String> uploadMultipart(AuthHttpClient client, String apiPath, String filename,
                                                 String contentType, byte[] data) throws Exception {
        var csrf = client.csrf();
        String boundary = "----DeliveryProofBoundary" + shortId();
        var body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(data);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + apiPath))
                .header("Cookie", "JSESSIONID=" + client.sessionId())
                .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json, application/problem+json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(AuthHttpClient client, String apiPath) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + apiPath))
                .header("Cookie", "JSESSIONID=" + client.sessionId())
                .GET().build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private AuthHttpClient loginRecipient(String phone) throws Exception {
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
        var client = new AuthHttpClient(port);
        var challenge = expect(202, client.post("/recipient-auth/otp-challenges", Map.of("phone", phone), client.csrf()));
        long recipientId = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone=:phone")
                .param("phone", phone).query(Long.class).single();
        String code = Files.readString(demoInboxDir.resolve(recipientId + ".txt"), StandardCharsets.UTF_8).strip();
        expect(200, client.post("/recipient-auth/login",
                Map.of("phone", phone, "challengeId", challenge.path("challengeId").asText(), "code", code), client.csrf()));
        return client;
    }

    private record CourierFixture(String loginName, long workerId) {}

    private CourierFixture createCourier(long network, String loginName) {
        LocalDateTime now = BeijingTime.now();
        long worker = insert(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:u, :no, 'NETWORK_COURIER', :name)
                """).param("u", network).param("no", "PW-" + shortId()).param("name", "凭证配送员-" + loginName));
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status,
                    must_change_password)
                VALUES (:u, :w, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).param("u", network).param("w", worker).param("login", loginName)
                .param("hash", passwords.encode("Proof-Pass-001")).update();
        LocalDateTime start = now.minusHours(1);
        long shift = insert(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:u, :d, :code, :s, :e)
                """).param("u", network).param("d", start.toLocalDate())
                .param("code", "PS-" + shortId()).param("s", start).param("e", start.plusHours(8)));
        jdbc.sql("INSERT INTO shift_member (shift_id, worker_id, duty_status) VALUES (:s, :w, 'ON_DUTY')")
                .param("s", shift).param("w", worker).update();
        return new CourierFixture(loginName, worker);
    }

    private AuthHttpClient loginCourier(String loginName) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.post("/employee-auth/login",
                Map.of("loginName", loginName, "password", "Proof-Pass-001"), client.csrf()));
        return client;
    }

    private long outForDelivery(long network, long worker, String waybill, String phone) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_worker_id, created_at, updated_at)
                VALUES (:n, :w, :phone, 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("n", network).param("w", waybill).param("phone", phone).param("worker", worker).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '凭证测试上门地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long shift = jdbc.sql("""
                SELECT s.id FROM duty_shift s JOIN shift_member m ON m.shift_id=s.id
                WHERE s.unit_id=:n AND m.worker_id=:w ORDER BY s.id DESC LIMIT 1
                """).param("n", network).param("w", worker).query(Long.class).single();
        long trip = insert(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, shift_id, worker_id, status, opened_at, route_version)
                VALUES (:u, :s, :w, 'OPEN', :now, 0)
                """).param("u", network).param("s", shift).param("w", worker).param("now", now));
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:t, :p, :e)")
                .param("t", trip).param("p", parcel).param("e", pickedEvent).update();
        return parcel;
    }

    private long event(long parcel, String type, String loginName) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'PROOF-TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()).param("login", loginName));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                SELECT :p, :t, id, unit_id, :op, :now, JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("p", parcel).param("t", type).param("op", operation)
                .param("now", BeijingTime.now()).param("login", loginName));
    }

    private void activateOnce(String loginName) throws Exception {
        boolean mustChange = jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:login")
                .param("login", loginName).query(Boolean.class).single();
        if (mustChange) {
            activate(port, loginName);
        }
    }

    private long insert(JdbcClient.StatementSpec spec) {
        var key = new GeneratedKeyHolder();
        spec.update(key, "id");
        return key.getKey().longValue();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}

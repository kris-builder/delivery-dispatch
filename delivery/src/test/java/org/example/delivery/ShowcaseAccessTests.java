package org.example.delivery;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.*;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "demo-showcase"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Test-Showcase-001")
class ShowcaseAccessTests {
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;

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
                    SELECT COUNT(*) FROM inbound_expected e JOIN parcel p ON p.id=e.parcel_id
                    JOIN parcel_event t ON t.id=p.active_task_event_id AND t.parcel_id=p.id
                    WHERE e.batch_id=:id AND p.task_method='HOME' AND t.event_type='TASK_SNAPSHOT_SYNTHETIC'
                      AND t.operation_receipt_id IS NULL AND t.task_source_batch_id=e.batch_id
                      AND p.task_consent_reference IS NULL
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
                    SELECT assigned_employee_id FROM parcel WHERE waybill_no=:bill
                    """).param("bill", lines.get(0).path("waybillNo").asText()).query(Long.class).single();
            try {
                jdbc.sql("UPDATE employee SET employment_active=FALSE WHERE id=:worker").param("worker", worker).update();
                var unavailable = expect(200, dispatcher.get("/staff/inbound-batches/" + id));
                assertEquals("IN_STATION", unavailable.path("expected").get(0).path("progress").asText());
            } finally {
                jdbc.sql("UPDATE employee SET employment_active=TRUE WHERE id=:worker").param("worker", worker).update();
            }
            assertNotEquals(id, expect(201, dispatcher.post(path, Map.of("requestId", "012345678902"),
                    dispatcher.csrf())).path("id").asText());
        }
    }

    @Test
    void legacyPublicRecipientRoutesAreUnmappedAndClosedEvenInShowcase() throws Exception {
        var patterns = requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream()).toList();
        assertTrue(patterns.stream().noneMatch(path -> path.startsWith("/api/v1/recipient-auth")
                || path.startsWith("/api/v1/me/")));
        try (var anonymous = new AuthHttpClient(port); var employee = new AuthHttpClient(port)) {
            expect(200, anonymous.get("/demo/availability"));
            expect(200, employee.login("dispatcher-zhou", "Test-Showcase-001"));
            assertEquals("EMPLOYEE", expect(200, employee.get("/auth/session")).path("type").asText());
            for (String path : new String[]{"/recipient-auth/otp-challenges", "/recipient-auth/login",
                    "/recipient-auth/demo-inbox"}) {
                expect(401, anonymous.post(path, Map.of(), anonymous.csrf()));
                expect(403, employee.post(path, Map.of(), employee.csrf()));
            }
            for (String path : new String[]{"/recipient-auth/session", "/me/parcels", "/me/parcels/1",
                    "/me/parcels/1/proof", "/me/parcels/1/pickup-code"}) {
                expect(401, anonymous.get(path));
                expect(403, employee.get(path));
            }
            expect(401, anonymous.get("/staff/parcels/1/proof"));
            assertEquals(0, jdbc.sql("""
                    SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                      AND table_name IN ('recipient_account','recipient_login_challenge')
                    """).query(Integer.class).single());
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

}

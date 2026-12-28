package org.example.delivery;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.ObjectMapper;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ai.cross-service", matches = "true")
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.address=127.0.0.1", "server.port=18518",
        "delivery.demo.temporary-password=Demo-Temporary-001", "delivery.rocketmq.enabled=false",
        "delivery.ai-support.enabled=true",
        "delivery.ai-support.base-url=http://127.0.0.1:18519",
        "delivery.ai-support.internal-token=interview-b-test-only-token-18519",
        "delivery.ai-support.scope-secret=interview-b-isolated-test-signing-key"
})
@Sql({"/recipient-tracking-fixtures.sql", "/ai-facade-contract-fixtures.sql"})
@Timeout(30)
class RecipientAiCrossServiceTests {
    @TempDir static Path inbox;
    @Autowired JdbcClient jdbc;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @Test
    void ownedHomeDeliveryTraversesRealPythonAndJavaFacade() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:18519/health"))
                    .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertEquals("deterministic", new ObjectMapper().readTree(health.body()).path("mode").asText());
        }
        try (var recipient = new AuthHttpClient(18518)) {
            String phone = "+8610000000101";
            String challenge = expect(202, recipient.post("/recipient-auth/otp-challenges", Map.of("phone", phone),
                    recipient.csrf())).path("challengeId").asText();
            long account = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                    .param("phone", phone).query(Long.class).single();
            String code = Files.readString(inbox.resolve(account + ".txt")).strip();
            expect(200, recipient.post("/recipient-auth/login", Map.of("phone", phone, "challengeId", challenge,
                    "code", code), recipient.csrf()));
            String parcel = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = 'AI-HOME'").query(String.class).single();
            String failed = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = 'AI-PENDING'").query(String.class).single();
            var response = recipient.post("/me/parcels/" + parcel + "/support-messages",
                    Map.of("question", "实际怎么交接的"), recipient.csrf());
            var reply = expect(200, response);
            assertTrue(response.headers().firstValue("X-Trace-Id").isPresent());
            assertFalse(reply.path("degraded").asBoolean(true));
            assertEquals("实际交接时间为北京时间 2024-12-01 11:28，交接方式为当面交接。", reply.path("answer").asText());
            assertEquals("DELIVERED_TO_RECIPIENT", reply.at("/facts/actualDelivery/kind").asText());
            assertFalse(response.body().contains("private-proof"));
            assertTrue(reply.at("/manualSupport/verificationSummary").asText().contains("AI-HOME"));
            var failure = expect(200, recipient.post("/me/parcels/" + failed + "/support-messages",
                    Map.of("question", "为什么显示未妥投"), recipient.csrf()));
            assertTrue(failure.path("answer").asText().contains("未联系上收件人"));
            assertTrue(failure.path("answer").asText().contains("人工核实"));
            String timing = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = 'AI-ETA'").query(String.class).single();
            var when = expect(200, recipient.post("/me/parcels/" + timing + "/support-messages",
                    Map.of("question", "还要多久送到"), recipient.csrf()));
            assertFalse(when.path("degraded").asBoolean());
            assertTrue(when.path("answer").asText().contains("正在派送"));
            assertTrue(when.path("answer").asText().contains("以实际交接为准"));
            assertTrue(when.at("/facts/eta").isMissingNode());
        }
    }
}

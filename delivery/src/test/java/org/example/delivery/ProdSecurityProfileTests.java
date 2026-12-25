package org.example.delivery;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("prod")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.ai-support.enabled=false"
})
class ProdSecurityProfileTests {
    @LocalServerPort int port;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    @Test
    void prodProfileBootsWithHardenedDefaultsAndBlocksDemoAndDocsRoutes() throws Exception {
        for (String forbiddenBean : List.of(
                "demoShowcaseData", "demoEmployeeData", "recipientDemoInbox",
                "showcaseAccessController", "liveBatchController")) {
            assertFalse(context.containsBean(forbiddenBean),
                    "Demo/showcase bean must not exist in prod profile: " + forbiddenBean);
        }

        var client = HttpClient.newHttpClient();
        var health = get(client, "/api/v1/system/health");
        assertEquals(200, health.statusCode());
        assertFalse(health.body().contains("components"), "prod health must not expose component details");

        // Verify Secure + HttpOnly cookie flags from application-prod.yaml on CSRF bootstrap.
        var csrfResponse = get(client, "/api/v1/auth/csrf");
        assertEquals(200, csrfResponse.statusCode());
        List<String> setCookies = csrfResponse.headers().allValues("Set-Cookie");
        String sessionCookie = setCookies.stream().filter(c -> c.startsWith("JSESSIONID=")).findFirst()
                .orElseThrow(() -> new AssertionError("Missing JSESSIONID Set-Cookie: " + setCookies));
        assertTrue(sessionCookie.contains("Secure"), "prod session cookie must carry Secure: " + sessionCookie);
        assertTrue(sessionCookie.contains("HttpOnly"), "prod session cookie must carry HttpOnly: " + sessionCookie);

        // Send a valid CSRF-authenticated POST to /api/v1/recipient-auth/demo-inbox and assert AuthorizationFilter rejects it.
        var csrfBody = json.readTree(csrfResponse.body());
        String cookiePair = sessionCookie.split(";", 2)[0];
        var demoInboxPost = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/recipient-auth/demo-inbox"))
                .header("Cookie", cookiePair)
                .header(csrfBody.path("headerName").asText(), csrfBody.path("token").asText())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"challengeId\":\"non-existent\"}"))
                .build();
        var demoInboxResponse = client.send(demoInboxPost, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, demoInboxResponse.statusCode(), "Expected 401 SESSION_REQUIRED for demo-inbox in prod");
        assertEquals("SESSION_REQUIRED", json.readTree(demoInboxResponse.body()).path("code").asText());

        for (String blocked : new String[]{
                "/api/v1/demo/availability",
                "/demo-proof/signoff-sample",
                "/api-docs.html",
                "/swagger-ui.html",
                "/swagger-ui/index.html",
                "/api/v1/openapi",
                "/api/v1/openapi.yaml",
                "/api/v1/system/env"
        }) {
            var response = get(client, blocked);
            assertTrue(response.statusCode() == 401 || response.statusCode() == 403,
                    "Expected 401/403 in prod for " + blocked + " but got " + response.statusCode());
        }

        // Fault drill controls must be strictly disabled in prod even if invoked directly.
        var outboxRelay = context.getBean(org.example.delivery.messaging.OutboxRelay.class);
        assertFalse(outboxRelay.isFaultDemoAllowed(), "fault demo must be disabled in prod profile");
        var pauseFailure = org.junit.jupiter.api.Assertions.assertThrows(
                org.example.delivery.web.ApiProblems.Failure.class, outboxRelay::pause);
        assertEquals("FAULT_DEMO_DISABLED", pauseFailure.code());
        var resumeFailure = org.junit.jupiter.api.Assertions.assertThrows(
                org.example.delivery.web.ApiProblems.Failure.class, () -> outboxRelay.resumeAndRelay(1L));
        assertEquals("FAULT_DEMO_DISABLED", resumeFailure.code());
        var redeliverFailure = org.junit.jupiter.api.Assertions.assertThrows(
                org.example.delivery.web.ApiProblems.Failure.class, () -> outboxRelay.redeliver(1L, 1L));
        assertEquals("FAULT_DEMO_DISABLED", redeliverFailure.code());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
}

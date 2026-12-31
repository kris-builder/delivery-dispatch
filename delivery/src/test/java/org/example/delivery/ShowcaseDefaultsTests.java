package org.example.delivery;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ShowcaseDefaultsTests {
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @Test
    void ordinaryServerHasNoShowcaseRoutesOrAccounts() throws Exception {
        try (var browser = new AuthHttpClient(port)) {
            assertNotEquals(200, browser.get("/demo/availability").statusCode());
            assertNotEquals(200, browser.get("/openapi").statusCode());
            assertNotEquals(200, browser.post("/recipient-auth/demo-inbox",
                    Map.of("challengeId", "unknown"), browser.csrf()).statusCode());
            expect(401, browser.post("/recipient-auth/otp-challenges", Map.of("phone", "+8610000000101"), browser.csrf()));
            assertEquals(0, jdbc.sql("""
                    SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                      AND table_name IN ('recipient_account','recipient_login_challenge')
                    """).query(Integer.class).single());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM employee_account").query(Integer.class).single());
        }
    }
}

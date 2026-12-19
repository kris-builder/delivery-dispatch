package org.example.delivery.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProdSafetyCheckTests {
    @Test
    void rejectsDemoProfiles() {
        var env = new MockEnvironment();
        env.setActiveProfiles("prod", "demo-showcase");
        var ex = assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(env).afterPropertiesSet());
        assertTrue(ex.getMessage().contains("demo-showcase"));
    }

    @Test
    void rejectsPlaceholderPasswordsAndSecrets() {
        var demoPassEnv = new MockEnvironment().withProperty("delivery.demo.temporary-password", "Demo1234!");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(demoPassEnv).afterPropertiesSet());

        var internalEnv = new MockEnvironment().withProperty("delivery.ai-support.internal-token", "local-ai-internal-token");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(internalEnv).afterPropertiesSet());

        var example = new MockEnvironment().withProperty("delivery.ai-support.internal-token",
                "replace-with-a-random-internal-service-token");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(example).afterPropertiesSet());

        var scopeEnv = new MockEnvironment().withProperty("delivery.ai-support.scope-secret", "local-ai-scope-secret");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(scopeEnv).afterPropertiesSet());
    }

    @Test
    void rejectsBlankSecretsWhenAiEnabledAndAcceptsValidProdConfig() {
        var missingEnv = new MockEnvironment()
                .withProperty("delivery.ai-support.enabled", "true")
                .withProperty("delivery.ai-support.internal-token", "real-internal-token")
                .withProperty("delivery.ai-support.scope-secret", "");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(missingEnv).afterPropertiesSet());

        var validEnv = new MockEnvironment()
                .withProperty("delivery.ai-support.enabled", "true")
                .withProperty("delivery.ai-support.internal-token", "real-internal-token")
                .withProperty("delivery.ai-support.scope-secret", "real-scope-secret");
        validEnv.setActiveProfiles("prod");
        assertDoesNotThrow(() -> new ProdSafetyCheck(validEnv).afterPropertiesSet());
    }
}

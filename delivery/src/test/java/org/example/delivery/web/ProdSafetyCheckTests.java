package org.example.delivery.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProdSafetyCheckTests {
    private static MockEnvironment validProdEnv() {
        var env = new MockEnvironment()
                .withProperty("server.servlet.session.cookie.secure", "true")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/delivery_prod")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Pass2026")
                .withProperty("management.endpoints.web.exposure.include", "health,info,metrics,prometheus")
                .withProperty("management.endpoint.health.show-details", "never")
                .withProperty("management.endpoint.health.show-components", "never")
                .withProperty("management.info.env.enabled", "false")
                .withProperty("springdoc.api-docs.enabled", "false")
                .withProperty("springdoc.swagger-ui.enabled", "false")
                .withProperty("delivery.ops.fault-demo-enabled", "false")
                .withProperty("delivery.ai-support.enabled", "true")
                .withProperty("delivery.ai-support.internal-token", "real-internal-token-987654")
                .withProperty("delivery.ai-support.scope-secret", "real-scope-secret-987654");
        env.setActiveProfiles("prod");
        return env;
    }

    @Test
    void acceptsValidHardenedProdConfig() {
        assertDoesNotThrow(() -> new ProdSafetyCheck(validProdEnv()).afterPropertiesSet());
    }

    @Test
    void rejectsDemoProfiles() {
        for (String profile : new String[]{"demo-showcase", "identity-demo", "recipient-demo"}) {
            var env = validProdEnv();
            env.setActiveProfiles("prod", profile);
            var ex = assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(env).afterPropertiesSet());
            assertTrue(ex.getMessage().contains("demo"));
        }
    }

    @Test
    void rejectsDemoCredentialsAndFaultInjectionSwitches() {
        var demoPass = validProdEnv().withProperty("delivery.demo.temporary-password", "Demo1234!");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(demoPass).afterPropertiesSet());

        var anyDemoPass = validProdEnv().withProperty("delivery.demo.temporary-password", "CustomTemp1!");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(anyDemoPass).afterPropertiesSet());

        var demoInbox = validProdEnv().withProperty("delivery.recipient.demo-inbox", "/tmp/demo-inbox");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(demoInbox).afterPropertiesSet());

        var faultDemo = validProdEnv().withProperty("delivery.ops.fault-demo-enabled", "true");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(faultDemo).afterPropertiesSet());
    }

    @Test
    void rejectsSwaggerInsecureCookieAndSensitiveActuatorExposure() {
        var apiDocs = validProdEnv().withProperty("springdoc.api-docs.enabled", "true");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(apiDocs).afterPropertiesSet());

        var swagger = validProdEnv().withProperty("springdoc.swagger-ui.enabled", "true");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(swagger).afterPropertiesSet());

        var insecureCookie = validProdEnv().withProperty("server.servlet.session.cookie.secure", "false");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(insecureCookie).afterPropertiesSet());

        var infoEnv = validProdEnv().withProperty("management.info.env.enabled", "true");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(infoEnv).afterPropertiesSet());

        var healthDetails = validProdEnv().withProperty("management.endpoint.health.show-details", "always");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(healthDetails).afterPropertiesSet());

        var healthComponents = validProdEnv().withProperty("management.endpoint.health.show-components", "when_authorized");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(healthComponents).afterPropertiesSet());

        var wildcardActuator = validProdEnv().withProperty("management.endpoints.web.exposure.include", "*");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(wildcardActuator).afterPropertiesSet());

        var envActuator = validProdEnv().withProperty("management.endpoints.web.exposure.include", "health,env");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(envActuator).afterPropertiesSet());

        var yamlListActuator = new MockEnvironment()
                .withProperty("server.servlet.session.cookie.secure", "true")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/delivery_prod")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Pass2026")
                .withProperty("management.endpoints.web.exposure.include[0]", "health")
                .withProperty("management.endpoints.web.exposure.include[1]", "env")
                .withProperty("management.endpoint.health.show-details", "never")
                .withProperty("management.endpoint.health.show-components", "never")
                .withProperty("management.info.env.enabled", "false")
                .withProperty("springdoc.api-docs.enabled", "false")
                .withProperty("springdoc.swagger-ui.enabled", "false")
                .withProperty("delivery.ops.fault-demo-enabled", "false");
        yamlListActuator.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(yamlListActuator).afterPropertiesSet());
    }

    @Test
    void rejectsWeakDbPasswordAndPlaceholderOrBlankAiSecrets() {
        var blankDb = validProdEnv().withProperty("spring.datasource.password", "");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(blankDb).afterPropertiesSet());

        var weakDb = validProdEnv().withProperty("spring.datasource.password", "delivery_app");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(weakDb).afterPropertiesSet());

        var placeholderDb = validProdEnv().withProperty("spring.datasource.password", "replace-with-strong-db-password");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(placeholderDb).afterPropertiesSet());

        var internalEnv = validProdEnv().withProperty("delivery.ai-support.internal-token", "local-ai-internal-token");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(internalEnv).afterPropertiesSet());

        var example = validProdEnv().withProperty("delivery.ai-support.internal-token",
                "replace-with-a-random-internal-service-token");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(example).afterPropertiesSet());

        var scopeEnv = validProdEnv().withProperty("delivery.ai-support.scope-secret", "local-ai-scope-secret");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(scopeEnv).afterPropertiesSet());

        var missingScope = validProdEnv().withProperty("delivery.ai-support.scope-secret", "");
        assertThrows(IllegalStateException.class, () -> new ProdSafetyCheck(missingScope).afterPropertiesSet());
    }
}

package org.example.delivery.web;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Startup safety guard for the prod profile: rejects demo profiles, demo/placeholder credentials,
 * insecure session cookie settings, and non-essential debug/docs/actuator exposure.
 */
@Component
@Profile("prod")
public class ProdSafetyCheck implements InitializingBean {
    private static final Set<String> WEAK_PASSWORDS = Set.of(
            "demo1234!", "delivery_app", "delivery_local", "123456", "password", "root", "admin", "changeme");
    private static final Set<String> FORBIDDEN_ACTUATOR_ENDPOINTS = Set.of(
            "*", "env", "beans", "heapdump", "threaddump", "shutdown", "configprops", "mappings");

    private final Environment environment;

    public ProdSafetyCheck(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        if (environment.acceptsProfiles(Profiles.of("identity-demo", "recipient-demo", "demo-showcase"))) {
            throw new IllegalStateException("prod profile 不允许与演示 profile 共存：identity-demo/recipient-demo/demo-showcase");
        }
        String temporary = environment.getProperty("delivery.demo.temporary-password", "").trim();
        if (!temporary.isEmpty()) {
            throw new IllegalStateException("prod profile 不允许配置演示临时密码 delivery.demo.temporary-password。");
        }
        String demoInbox = environment.getProperty("delivery.recipient.demo-inbox", "").trim();
        if (!demoInbox.isEmpty()) {
            throw new IllegalStateException("prod profile 不允许启用演示收件人验证码目录 delivery.recipient.demo-inbox。");
        }
        if (environment.getProperty("delivery.ops.fault-demo-enabled", Boolean.class, false)) {
            throw new IllegalStateException("prod profile 禁止开启故障演练注入开关 delivery.ops.fault-demo-enabled。");
        }
        if (environment.getProperty("springdoc.api-docs.enabled", Boolean.class, false)
                || environment.getProperty("springdoc.swagger-ui.enabled", Boolean.class, false)) {
            throw new IllegalStateException("prod profile 禁止对外暴露 OpenAPI/Swagger 接口文档。");
        }
        if (!environment.getProperty("server.servlet.session.cookie.secure", Boolean.class, false)) {
            throw new IllegalStateException("prod profile 必须开启 server.servlet.session.cookie.secure=true。");
        }
        if (environment.getProperty("management.info.env.enabled", Boolean.class, false)) {
            throw new IllegalStateException("prod profile 禁止开启 management.info.env.enabled。");
        }
        String healthDetails = environment.getProperty("management.endpoint.health.show-details", "never").trim();
        if (!"never".equalsIgnoreCase(healthDetails)) {
            throw new IllegalStateException("prod profile 要求 management.endpoint.health.show-details=never。");
        }
        String healthComponents = environment.getProperty("management.endpoint.health.show-components", "never").trim();
        if (!"never".equalsIgnoreCase(healthComponents)) {
            throw new IllegalStateException("prod profile 要求 management.endpoint.health.show-components=never。");
        }
        List<String> exposed = Binder.get(environment)
                .bind("management.endpoints.web.exposure.include", Bindable.listOf(String.class))
                .orElse(List.of());
        boolean hasForbidden = exposed.stream()
                .flatMap(entry -> Arrays.stream(entry.split(",")))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .anyMatch(FORBIDDEN_ACTUATOR_ENDPOINTS::contains);
        if (hasForbidden) {
            throw new IllegalStateException("prod profile 禁止暴露高敏 Actuator 端点：" + String.join(",", exposed));
        }
        String dbUrl = environment.getProperty("spring.datasource.url", "").trim();
        String dbPassword = environment.getProperty("spring.datasource.password", "").trim();
        if (!dbUrl.isEmpty() && dbPassword.isEmpty()) {
            throw new IllegalStateException("prod profile 配置数据源时必须提供非空的数据库密码。");
        }
        if (!dbPassword.isEmpty() && isWeakOrPlaceholder(dbPassword)) {
            throw new IllegalStateException("prod profile 检测到弱密码或占位数据库密码，请通过环境变量显式配置强口令。");
        }
        String internal = environment.getProperty("delivery.ai-support.internal-token", "").trim();
        if ("local-ai-internal-token".equals(internal) || isPlaceholder(internal)) {
            throw new IllegalStateException("prod profile 检测到默认内部服务令牌，请通过环境变量显式配置。");
        }
        String scopeSecret = environment.getProperty("delivery.ai-support.scope-secret", "").trim();
        if ("local-ai-scope-secret".equals(scopeSecret) || isPlaceholder(scopeSecret)) {
            throw new IllegalStateException("prod profile 检测到默认 AI 作用域签名密钥，请通过环境变量显式配置。");
        }
        if (environment.getProperty("delivery.ai-support.enabled", Boolean.class, false)) {
            if (internal.isBlank()) {
                throw new IllegalStateException("prod profile 启用 AI 客服时必须配置 INTERNAL_SERVICE_TOKEN。");
            }
            if (scopeSecret.isBlank()) {
                throw new IllegalStateException("prod profile 启用 AI 客服时必须配置 AI_SUPPORT_SCOPE_SECRET。");
            }
        }
    }

    private static boolean isWeakOrPlaceholder(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return WEAK_PASSWORDS.contains(lower) || lower.startsWith("replace-with-");
    }

    private static boolean isPlaceholder(String value) {
        return value.toLowerCase(Locale.ROOT).startsWith("replace-with-");
    }
}

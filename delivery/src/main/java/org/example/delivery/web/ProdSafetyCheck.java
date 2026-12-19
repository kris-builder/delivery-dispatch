package org.example.delivery.web;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Startup safety guard for the prod profile: rejects demo profiles,
 * placeholder demo passwords, and placeholder or missing AI service credentials.
 */
@Component
@Profile("prod")
public class ProdSafetyCheck implements InitializingBean {
    private final Environment environment;

    public ProdSafetyCheck(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        if (environment.acceptsProfiles(Profiles.of("identity-demo", "recipient-demo", "demo-showcase"))) {
            throw new IllegalStateException("prod profile 不允许与演示 profile 共存：identity-demo/recipient-demo/demo-showcase");
        }
        String temporary = environment.getProperty("delivery.demo.temporary-password", "");
        if ("Demo1234!".equals(temporary)) {
            throw new IllegalStateException("prod profile 检测到默认演示临时密码，请通过环境变量显式配置。");
        }
        String internal = environment.getProperty("delivery.ai-support.internal-token", "");
        if ("local-ai-internal-token".equals(internal.trim()) || internal.trim().startsWith("replace-with-")) {
            throw new IllegalStateException("prod profile 检测到默认内部服务令牌，请通过环境变量显式配置。");
        }
        String scopeSecret = environment.getProperty("delivery.ai-support.scope-secret", "");
        if ("local-ai-scope-secret".equals(scopeSecret.trim()) || scopeSecret.trim().startsWith("replace-with-")) {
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
}

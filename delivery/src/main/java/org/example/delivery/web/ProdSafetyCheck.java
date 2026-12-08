package org.example.delivery.web;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * 生产启动断言：prod profile 下拒绝任何演示 profile 与默认演示口令共存，
 * 保证演示后门（identity-demo / recipient-demo / demo-showcase）不可能进入生产。
 * 见 docs/PROFILE-MATRIX.md 与审查报告 R9。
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
        if ("local-ai-internal-token".equals(internal)) {
            throw new IllegalStateException("prod profile 检测到默认内部服务令牌，请通过环境变量显式配置。");
        }
    }
}
package org.example.delivery.tracking;

import java.net.URI;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.Assert;

@ConfigurationProperties("delivery.ai-support")
public record AiSupportProperties(@DefaultValue("true") boolean enabled,
                                  @DefaultValue("http://127.0.0.1:18081") URI baseUrl,
                                  @DefaultValue("local-ai-internal-token") String internalToken,
                                  @DefaultValue("local-ai-scope-secret") String scopeSecret,
                                  @DefaultValue("5000") long timeoutMs,
                                  @DefaultValue("30") long scopeTtlSeconds,
                                  @DefaultValue("400-800-0101") String serviceHotline) {
    public AiSupportProperties {
        Assert.isTrue(baseUrl.getHost() != null && ("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                && baseUrl.getRawUserInfo() == null && baseUrl.getRawQuery() == null && baseUrl.getRawFragment() == null,
                "delivery.ai-support.base-url must be an HTTP(S) service URL");
        Assert.isTrue(timeoutMs > 0 && scopeTtlSeconds > 0, "AI support timeout and scope TTL must be positive");
        Assert.hasText(internalToken, "AI support internal token is required");
        Assert.hasText(scopeSecret, "AI support scope secret is required");
        Assert.hasText(serviceHotline, "AI support hotline is required");
    }
}

package org.example.delivery.tracking;

import java.net.URI;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.Assert;

@ConfigurationProperties("delivery.ai-support")
public record AiSupportProperties(@DefaultValue("false") boolean enabled,
                                  @DefaultValue("http://127.0.0.1:18081") URI baseUrl,
                                  String internalToken,
                                  String scopeSecret,
                                  @DefaultValue("5000") long timeoutMs,
                                  @DefaultValue("30") long scopeTtlSeconds,
                                  @DefaultValue("400-800-0101") String serviceHotline) {
    public AiSupportProperties {
        Assert.isTrue(baseUrl.getHost() != null && ("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                && baseUrl.getRawUserInfo() == null && baseUrl.getRawQuery() == null && baseUrl.getRawFragment() == null,
                "delivery.ai-support.base-url must be an HTTP(S) service URL");
        Assert.isTrue(timeoutMs > 0 && scopeTtlSeconds > 0, "AI support timeout and scope TTL must be positive");
        if (enabled) {
            Assert.isTrue(validCredential(internalToken) && validCredential(scopeSecret)
                    && !internalToken.equals(scopeSecret),
                    "Enabled AI support requires distinct INTERNAL_SERVICE_TOKEN and AI_SUPPORT_SCOPE_SECRET credentials "
                            + "with at least 32 non-whitespace characters and no example values");
        }
        Assert.hasText(serviceHotline, "AI support hotline is required");
    }

    private static boolean validCredential(String value) {
        if (value == null || value.length() < 32 || value.chars().anyMatch(Character::isWhitespace)) return false;
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        return !lower.startsWith("replace-with-") && !lower.startsWith("local-ai-");
    }
}

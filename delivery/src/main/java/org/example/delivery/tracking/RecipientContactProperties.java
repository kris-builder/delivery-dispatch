package org.example.delivery.tracking;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.Assert;

/** 收件人查件页业务联系兜底热线配置（保管方无公开电话时使用）。 */
@ConfigurationProperties("delivery.recipient-contact")
public record RecipientContactProperties(@DefaultValue("400-800-0101") String serviceHotline) {
    public RecipientContactProperties {
        Assert.hasText(serviceHotline, "recipient contact hotline is required");
    }
}
package org.example.delivery.tracking;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 收件人查件页业务联系兜底热线配置（保管方无公开电话时使用）。留空表示不启用兜底，不展示拨号链接。 */
@ConfigurationProperties("delivery.recipient-contact")
public record RecipientContactProperties(@DefaultValue("") String serviceHotline) {
    public RecipientContactProperties {
        serviceHotline = serviceHotline == null ? "" : serviceHotline.trim();
    }
}
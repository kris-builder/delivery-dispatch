package org.example.delivery.fulfillment;

import java.util.ArrayList;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class ZtoWaybillAdapter implements BrandWaybillAdapter {
    @Override
    public String brandCode() {
        return "ZTO";
    }

    @Override
    public String parseGridCode(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return null;
        }
        JsonNode segments = payload.path("routingSegments");
        if (!segments.isArray() || segments.size() != 3) {
            throw InboundBatches.invalid("中通路由须包含三段编码。");
        }
        var parts = new ArrayList<String>(3);
        for (int i = 0; i < segments.size(); i++) {
            String part = InboundBatches.requiredText(segments.get(i), 32, "中通路由段");
            if (!part.matches("[A-Za-z0-9]+")) {
                throw InboundBatches.invalid("中通路由段须由字母或数字组成。");
            }
            parts.add(part);
        }
        return InboundBatches.requiredText(String.join("-", parts), 32, "中通三段码");
    }
}

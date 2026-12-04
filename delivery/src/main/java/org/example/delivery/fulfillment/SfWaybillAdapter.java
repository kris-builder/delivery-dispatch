package org.example.delivery.fulfillment;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class SfWaybillAdapter implements BrandWaybillAdapter {
    @Override
    public String brandCode() {
        return "SF";
    }

    @Override
    public String parseGridCode(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return null;
        }
        String code = InboundBatches.requiredText(payload.path("routing").get("threeSegmentCode"), 32, "顺丰三段码");
        if (!code.matches("[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2}")) {
            throw InboundBatches.invalid("顺丰三段码须包含三段字母或数字。");
        }
        return code;
    }
}

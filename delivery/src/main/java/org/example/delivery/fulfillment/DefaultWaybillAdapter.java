package org.example.delivery.fulfillment;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class DefaultWaybillAdapter implements BrandWaybillAdapter {
    @Override
    public String brandCode() {
        return null;
    }

    @Override
    public String parseGridCode(JsonNode payload) {
        return null;
    }
}

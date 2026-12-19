package org.example.delivery.fulfillment;

import java.util.regex.Pattern;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class SfWaybillAdapter implements BrandWaybillAdapter {
    private static final Pattern WAYBILL_NO = Pattern.compile("SF[0-9]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern GRID_CODE = Pattern.compile("[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2}");

    @Override
    public String brandCode() {
        return "SF";
    }

    @Override
    public boolean matchesWaybillNo(String waybillNo) {
        return WAYBILL_NO.matcher(waybillNo).matches();
    }

    @Override
    public String parseGridCode(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return null;
        }
        String code = InboundBatches.requiredText(payload.path("routing").get("threeSegmentCode"), 32, "顺丰三段码");
        if (!GRID_CODE.matcher(code).matches()) {
            throw InboundBatches.invalid("顺丰三段码须包含三段字母或数字。");
        }
        return code;
    }
}

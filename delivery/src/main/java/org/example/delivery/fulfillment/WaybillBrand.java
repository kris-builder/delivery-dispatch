package org.example.delivery.fulfillment;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/** Carrier identity only; nothing here provides a delivery area or decodes routing data. */
final class WaybillBrand {
    private static final Set<String> SUPPORTED = Set.of("SF", "ZTO");
    private static final Pattern SF = Pattern.compile("SF[0-9]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern ZTO = Pattern.compile("ZTO[0-9]+", Pattern.CASE_INSENSITIVE);

    private WaybillBrand() {}

    static boolean isSupplied(JsonNode input) {
        return input != null && !input.isNull() && !(input.isTextual() && input.asText().isBlank());
    }

    static String explicit(JsonNode input) {
        if (!isSupplied(input)) return null;
        String brand = InboundBatches.requiredText(input, 32, "品牌编码").toUpperCase(Locale.ROOT);
        if (!SUPPORTED.contains(brand)) {
            throw InboundBatches.invalid("不支持该运单品牌，请核对品牌编码。");
        }
        return brand;
    }

    static String infer(String waybill) {
        if (SF.matcher(waybill).matches()) return "SF";
        if (ZTO.matcher(waybill).matches()) return "ZTO";
        return null;
    }

    static String merge(String stored, String explicit) {
        if (stored != null && explicit != null && !stored.equals(explicit)) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_BRAND_CONFLICT",
                    "来源品牌与已登记的运单不一致，请核对面单。");
        }
        return stored == null ? explicit : stored;
    }
}

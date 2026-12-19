package org.example.delivery.fulfillment;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class BrandWaybillAdapterFactory {
    private final DefaultWaybillAdapter fallback;
    private final Map<String, BrandWaybillAdapter> brands;

    BrandWaybillAdapterFactory(DefaultWaybillAdapter fallback, List<BrandWaybillAdapter> adapters) {
        this.fallback = fallback;
        this.brands = adapters.stream().filter(adapter -> adapter != fallback)
                .collect(Collectors.toUnmodifiableMap(BrandWaybillAdapter::brandCode, Function.identity()));
    }

    public BrandWaybillAdapter.Waybill parse(JsonNode waybillNo, JsonNode brandCode, JsonNode payload) {
        String waybill = InboundBatches.requiredText(waybillNo, 64, "运单号");
        return parse(waybill, brandCode, payload, null);
    }

    BrandWaybillAdapter.Waybill parse(String waybill, JsonNode brandCode, JsonNode payload, String registeredBrand) {
        BrandWaybillAdapter adapter;
        if (hasBrandCode(brandCode)) {
            adapter = resolve(InboundBatches.requiredText(brandCode, 32, "品牌编码").toUpperCase(Locale.ROOT));
        } else if (registeredBrand != null) {
            adapter = resolve(registeredBrand);
        } else {
            adapter = inferAdapter(waybill);
        }
        return new BrandWaybillAdapter.Waybill(waybill, adapter.brandCode(), adapter.parseGridCode(payload));
    }

    static boolean hasBrandCode(JsonNode input) {
        return input != null && !input.isNull() && !(input.isTextual() && input.asText().isBlank());
    }

    BrandWaybillAdapter inferAdapter(String waybill) {
        var matches = brands.values().stream().filter(adapter -> adapter.matchesWaybillNo(waybill)).limit(2).toList();
        return matches.size() == 1 ? matches.getFirst() : fallback;
    }

    private BrandWaybillAdapter resolve(String code) {
        var adapter = brands.get(code);
        if (adapter == null) {
            throw InboundBatches.invalid("不支持该运单品牌，请核对品牌编码。");
        }
        return adapter;
    }
}

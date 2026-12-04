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
        BrandWaybillAdapter adapter = resolve(brandCode);
        return new BrandWaybillAdapter.Waybill(waybill, adapter.brandCode(), adapter.parseGridCode(payload));
    }

    private BrandWaybillAdapter resolve(JsonNode input) {
        if (input == null || input.isNull()) {
            return fallback;
        }
        String code = InboundBatches.requiredText(input, 32, "品牌编码").toUpperCase(Locale.ROOT);
        var adapter = brands.get(code);
        if (adapter == null) {
            throw InboundBatches.invalid("不支持该运单品牌，请核对品牌编码。");
        }
        return adapter;
    }
}

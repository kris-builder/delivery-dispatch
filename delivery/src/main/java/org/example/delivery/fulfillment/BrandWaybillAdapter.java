package org.example.delivery.fulfillment;

import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

public interface BrandWaybillAdapter {
    String brandCode();

    default boolean matchesWaybillNo(String waybillNo) {
        return false;
    }

    String parseGridCode(JsonNode payload);

    record Waybill(String waybillNo, String brandCode, String gridCode) {}

    record Metadata(String brandCode, String gridCode) {
        Metadata merge(Waybill input) {
            if ((input.brandCode() != null && brandCode != null && !brandCode.equals(input.brandCode()))
                    || (input.gridCode() != null && gridCode != null && !gridCode.equals(input.gridCode()))) {
                throw new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_BRAND_CONFLICT",
                        "品牌或三段码与已登记的运单不一致，请核对面单。");
            }
            return new Metadata(brandCode == null ? input.brandCode() : brandCode,
                    gridCode == null ? input.gridCode() : gridCode);
        }
    }
}

package org.example.delivery.fulfillment;

import java.util.ArrayList;
import java.util.regex.Pattern;

import org.example.delivery.web.ApiProblems;
import tools.jackson.databind.JsonNode;

/**
 * Read-only compatibility for replaying a V42-or-earlier fingerprint. Never called when
 * deriving a new request fingerprint, writing parcel metadata, or matching an address.
 */
final class RetiredRoutingFingerprint {
    private static final Pattern SF_FORMAT = Pattern.compile("[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2}");
    private static final Pattern ZTO_SEGMENT = Pattern.compile("[A-Za-z0-9]+");

    private RetiredRoutingFingerprint() {}

    static boolean hasPayload(JsonNode legacyPayload) {
        return legacyPayload != null && !legacyPayload.isNull();
    }

    static String formerGridValue(JsonNode legacyPayload, String brand) {
        if (!hasPayload(legacyPayload)) return null;
        if ("SF".equals(brand)) {
            String code = InboundBatches.requiredText(legacyPayload.path("routing").get("threeSegmentCode"), 32, "旧版路由码");
            if (!SF_FORMAT.matcher(code).matches()) throw invalid();
            return code;
        }
        if ("ZTO".equals(brand)) {
            JsonNode segments = legacyPayload.path("routingSegments");
            if (!segments.isArray() || segments.size() != 3) throw invalid();
            var parts = new ArrayList<String>(3);
            for (var segment : segments) {
                String part = InboundBatches.requiredText(segment, 32, "旧版路由段");
                if (!ZTO_SEGMENT.matcher(part).matches()) throw invalid();
                parts.add(part);
            }
            return InboundBatches.requiredText(String.join("-", parts), 32, "旧版路由码");
        }
        return null;
    }

    private static ApiProblems.Failure invalid() {
        return InboundBatches.invalid("无法核对旧版路由指纹。");
    }
}

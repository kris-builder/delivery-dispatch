package org.example.delivery.fulfillment;

import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class WaybillBrandTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void recognizesSourceBrandIndependentlyOfDestination() {
        assertEquals("SF", WaybillBrand.explicit(json.readTree("\"sf\"")));
        assertEquals("ZTO", WaybillBrand.explicit(json.readTree("\"ZTO\"")));
        assertNull(WaybillBrand.explicit(json.readTree("\" \"")));
        assertThrows(ApiProblems.Failure.class, () -> WaybillBrand.explicit(json.readTree("\"unknown\"")));
        assertEquals("SF", WaybillBrand.infer("sf0123456789012"));
        assertEquals("ZTO", WaybillBrand.infer("ZTO01234567890123"));
        assertNull(WaybillBrand.infer("00SF0123"));
        assertNull(WaybillBrand.infer("SFUNKNOWN"));
    }

    @Test
    void waybillIdentityRejectsSurroundingWhitespaceRatherThanTrimming() {
        assertEquals("SF0123", InboundBatches.requiredText(json.readTree("\"SF0123\""), 64, "waybill"));
        assertThrows(ApiProblems.Failure.class,
                () -> InboundBatches.requiredText(json.readTree("\" SF0123 \""), 64, "waybill"));
        assertEquals("sf0123", InboundBatches.requiredText(json.readTree("\"sf0123\""), 64, "waybill"));
    }

    @Test
    void preservesRecordedBrandAndRejectsConflictingExplicitIdentity() {
        assertEquals("ZTO", WaybillBrand.merge("ZTO", null));
        assertEquals("ZTO", WaybillBrand.merge(null, "ZTO"));
        assertEquals("ZTO", WaybillBrand.merge("ZTO", "ZTO"));
        assertThrows(ApiProblems.Failure.class, () -> WaybillBrand.merge("ZTO", "SF"));
    }

    @Test
    void canRecognizeHistoricalFingerprintsWithoutGuessingMalformedValues() {
        assertEquals("01-WH-Ab9", RetiredRoutingFingerprint.formerGridValue(json.readTree("""
                {"routing":{"threeSegmentCode":"01-WH-Ab9"}}
                """), "SF"));
        assertEquals("09-HB-b2", RetiredRoutingFingerprint.formerGridValue(json.readTree("""
                {"routingSegments":["09","HB","b2"]}
                """), "ZTO"));
        assertThrows(ApiProblems.Failure.class, () -> RetiredRoutingFingerprint.formerGridValue(json.readTree("""
                {"routingSegments":[9,"HB","b2"]}
                """), "ZTO"));
    }
}

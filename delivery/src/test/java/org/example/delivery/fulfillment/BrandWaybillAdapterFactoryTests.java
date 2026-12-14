package org.example.delivery.fulfillment;

import java.util.List;

import org.example.delivery.fulfillment.BrandWaybillAdapter.Waybill;
import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class BrandWaybillAdapterFactoryTests {
    private final ObjectMapper json = new ObjectMapper();
    private final DefaultWaybillAdapter fallback = new DefaultWaybillAdapter();
    private final BrandWaybillAdapterFactory brands = new BrandWaybillAdapterFactory(fallback,
            List.of(fallback, new SfWaybillAdapter(), new ZtoWaybillAdapter()));

    @Test
    void parsesBothBrandPayloadsAndKeepsExactWaybills() {
        assertEquals(new Waybill("00SFabc", "SF", "01-WH-Ab9"),
                brands.parse(read("\"00SFabc\""), read("\"sf\""), read("""
                        {"routing":{"threeSegmentCode":"01-WH-Ab9"}}
                        """)));
        assertEquals(new Waybill("00ZTOxyz", "ZTO", "09-HB-b2"),
                brands.parse(read("\"00ZTOxyz\""), read("\"ZTO\""), read("""
                        {"routingSegments":["09","HB","b2"]}
                        """)));
    }

    @Test
    void defaultsForLegacyRequests() {
        assertEquals(new Waybill("000a", null, null), brands.parse(read("\"000a\""), null, null));
        assertEquals(new Waybill("01234567890123", null, null),
                brands.parse(read("\"01234567890123\""), null, null));
        assertEquals(new Waybill("SFUNKNOWN", null, null), brands.parse(read("\"SFUNKNOWN\""), null, null));
    }

    @Test
    void infersBrandsFromRecognizableWaybillsAndKeepsOriginalCase() {
        assertEquals(new Waybill("sf0123456789012", "SF", null),
                brands.parse(read("\"sf0123456789012\""), null, null));
        assertEquals(new Waybill("ZTO01234567890123", "ZTO", "09-HB-b2"),
                brands.parse(read("\"ZTO01234567890123\""), read("\" \""), read("""
                        {"routingSegments":["09","HB","b2"]}
                        """)));
    }

    @Test
    void rejectsUnknownBrandsAndInvalidSegments() {
        assertThrows(ApiProblems.Failure.class,
                () -> brands.parse(read("\"000a\""), read("\"UNKNOWN\""), null));
        assertThrows(ApiProblems.Failure.class,
                () -> brands.parse(read("\"000a\""), read("\"ZTO\""), read("""
                        {"routingSegments":[1,"HB","b2"]}
                        """)));
    }

    private JsonNode read(String value) {
        return json.readTree(value);
    }
}

package org.example.delivery.station;

import java.util.List;

import org.example.delivery.fulfillment.InboundAreaMatcher.Area;
import org.example.delivery.fulfillment.InboundAreaMatcher.Match;
import org.example.delivery.fulfillment.InboundAreaMatcher.PendingReason;
import org.example.delivery.station.AreaRules.AddressCandidate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class ExactAddressRuleTests {
    private static final Area EAST = new Area(1, "东");
    private static final Area WEST = new Area(2, "西");

    @Test
    void onlyWhitespaceIsNormalized() {
        assertEquals("海棠小区2期3栋", AreaRules.removeAddressWhitespace("海 棠　小区2期\t3栋"));
        assertNotEquals(AreaRules.removeAddressWhitespace("海棠小区二期"), AreaRules.removeAddressWhitespace("海棠小区三期"));
        assertNotEquals(AreaRules.removeAddressWhitespace("海棠3栋"), AreaRules.removeAddressWhitespace("海棠2栋"));
        assertEquals("", AreaRules.removeAddressWhitespace(null));
    }

    @Test
    void singleEffectiveAreaMatchesButAnUnknownDisabledOrConflictedTargetDoesNot() {
        assertEquals(new Match(null, PendingReason.NO_EFFECTIVE_RULE), AreaRules.selectAddressCandidate(List.of()));
        var east = new AddressCandidate(EAST, true);
        assertEquals(new Match(EAST, null), AreaRules.selectAddressCandidate(List.of(east)));
        assertEquals(new Match(EAST, null), AreaRules.selectAddressCandidate(List.of(east, east)));
        assertEquals(new Match(null, PendingReason.MATCH_UNCONFIRMED),
                AreaRules.selectAddressCandidate(List.of(new AddressCandidate(EAST, false))));
        for (boolean westActive : new boolean[] { true, false }) {
            assertEquals(new Match(null, PendingReason.MATCH_UNCONFIRMED),
                    AreaRules.selectAddressCandidate(List.of(east, new AddressCandidate(WEST, westActive))));
        }
    }
}

package org.example.delivery.eta;

import java.time.LocalDateTime;
import java.util.List;

import org.example.delivery.eta.EtaDistribution.Sample;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EtaDistributionTests {
    private final LocalDateTime now = LocalDateTime.parse("2026-12-02T23:50:00");

    @Test
    void predictsAcrossBeijingMidnightUsingNarrowDistribution() {
        var samples = List.of(60, 120, 180, 240, 300).stream()
                .map(seconds -> new Sample(1L, 22, true, seconds)).toList();
        var estimate = EtaDistribution.estimate(now, 1L, true, 3, samples);
        assertEquals("NARROW", estimate.level());
        assertEquals("2026-12-02T23:54+08:00", estimate.from().toString());
        assertEquals("2026-12-03T00:06+08:00", estimate.until().toString());
    }

    @Test
    void fallsBackToTheNetworkAndWithholdsAnInsufficientWindow() {
        var samples = List.of(60, 120, 180, 240, 300).stream()
                .map(seconds -> new Sample(2L, 8, false, seconds)).toList();
        assertEquals("WIDE", EtaDistribution.estimate(now, 1L, true, 0, samples).level());
        var unavailable = EtaDistribution.estimate(now, 1L, true, 0, samples.subList(0, 4));
        assertEquals("UNAVAILABLE", unavailable.level());
        assertNull(unavailable.from());
        assertNull(unavailable.until());
    }
}

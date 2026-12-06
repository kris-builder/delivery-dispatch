package org.example.delivery.eta;

import java.time.OffsetDateTime;

import org.example.delivery.fulfillment.TripPresence.EtaRoadSignal;

final class EnhancedEta {
    private EnhancedEta() {}

    static EtaReplay.Prediction predict(OffsetDateTime at, long tripId, long version, int remaining,
                                        Integer lowerSegment, Integer upperSegment, EtaRoadSignal road) {
        if (road == null || lowerSegment == null || upperSegment == null
                || road.tripId() != tripId || road.routeVersion() != version || road.remainingStops() != remaining
                || road.travelDurationSeconds() < 0 || road.travelDurationSeconds() > Integer.MAX_VALUE
                || road.positionCapturedAt() == null || road.calculatedAt() == null || road.expiresAt() == null
                || road.positionCapturedAt().isAfter(road.calculatedAt())
                || road.calculatedAt().isAfter(at) || !road.expiresAt().isAfter(at)) {
            return null;
        }
        // Historical segments combine driving and service. Until service is measured separately,
        // allocate half of each segment percentile to service, including the target handoff.
        long stops = remaining + 1L;
        long lower = stops * lowerSegment / 2;
        long upper = (stops * upperSegment + 1) / 2;
        return new EtaReplay.Prediction(at.plusSeconds(road.travelDurationSeconds() + lower),
                at.plusSeconds(road.travelDurationSeconds() + upper));
    }
}

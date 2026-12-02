package org.example.delivery.eta;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import org.example.delivery.time.BeijingTime;

final class EtaDistribution {
    private static final int MIN_SAMPLES = 5;

    private EtaDistribution() {}

    static Window estimate(LocalDateTime now, Long area, boolean multiParcel, int remainingStops,
                           List<Sample> history) {
        int bucket = bucketStartHour(now.getHour());
        var narrow = history.stream()
                .filter(sample -> area != null && area.equals(sample.areaId())
                        && bucket == sample.bucketStartHour() && multiParcel == sample.multiParcel())
                .map(Sample::seconds).sorted().toList();
        if (narrow.size() >= MIN_SAMPLES) {
            return window(now, remainingStops, "NARROW", narrow.size(), history.size(), narrow);
        }
        if (history.size() >= MIN_SAMPLES) {
            return window(now, remainingStops, "WIDE", narrow.size(), history.size(),
                    history.stream().map(Sample::seconds).sorted().toList());
        }
        return new Window("UNAVAILABLE", narrow.size(), history.size(), null, null, null, null);
    }

    private static Window window(LocalDateTime now, int remainingStops, String level,
                                 int narrowCount, int wideCount, List<Integer> seconds) {
        int lower = percentile(seconds, 0.20);
        int upper = percentile(seconds, 0.80);
        long legs = remainingStops + 1L;
        return new Window(level, narrowCount, wideCount, lower, upper,
                BeijingTime.fromDatabase(now.plusSeconds(legs * lower)),
                BeijingTime.fromDatabase(now.plusSeconds(legs * upper)));
    }

    private static int percentile(List<Integer> sorted, double percentile) {
        return sorted.get((int) Math.ceil(sorted.size() * percentile) - 1);
    }

    static int bucketStartHour(int hour) {
        return hour / 2 * 2;
    }

    record Sample(Long areaId, int bucketStartHour, boolean multiParcel, int seconds) {}
    record Window(String level, int narrowCount, int wideCount, Integer lowerSeconds, Integer upperSeconds,
                  OffsetDateTime from, OffsetDateTime until) {}
}

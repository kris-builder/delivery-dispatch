package org.example.delivery.time;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

public final class BeijingTime {
    public static final ZoneOffset OFFSET = ZoneOffset.ofHours(8);
    private static volatile Clock clock = Clock.system(OFFSET);

    private BeijingTime() {}

    public static LocalDateTime now() {
        return LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    public static LocalDate today() {
        return now().toLocalDate();
    }

    public static void useFixedClock(LocalDateTime beijingNow) {
        clock = Clock.fixed(beijingNow.toInstant(OFFSET), OFFSET);
    }

    public static void resetClock() {
        clock = Clock.system(OFFSET);
    }

    public static LocalDateTime forDatabase(Instant instant) {
        return LocalDateTime.ofInstant(instant, OFFSET).truncatedTo(ChronoUnit.MICROS);
    }

    public static OffsetDateTime fromDatabase(LocalDateTime timestamp) {
        return timestamp.atOffset(OFFSET);
    }
}

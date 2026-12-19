package org.example.delivery.fulfillment;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PickupCodeAttemptsTests {
    @Test
    void concurrentRequestsCannotExceedRemainingBudget() throws Exception {
        var attempts = new PickupCodeAttempts(5, 15);
        attempts.recordFailure(1, 2, 3);
        var admitted = new java.util.concurrent.atomic.AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        attempts.reserve(1, 2, 3);
                        admitted.incrementAndGet();
                    } catch (ApiProblems.Failure locked) {
                        assertEquals("PICKUP_CODE_LOCKED", locked.code());
                    }
                }));
            }
            for (var future : futures) future.get(5, TimeUnit.SECONDS);
        }
        assertEquals(4, admitted.get());
        for (int i = 0; i < 4; i++) attempts.finish(1, 2, 3, false);
        for (int i = 0; i < 4; i++) attempts.recordFailure(1, 2, 3);
        assertThrows(ApiProblems.Failure.class, () -> attempts.requireNotLocked(1, 2, 3));
    }

    @Test
    void locksAfterThresholdAndResetsCleanly() {
        var attempts = new PickupCodeAttempts(5, 15);
        for (int i = 0; i < 4; i++) {
            attempts.recordFailure(1, 2, 3);
            assertDoesNotThrow(() -> attempts.requireNotLocked(1, 2, 3));
        }
        attempts.recordFailure(1, 2, 3);
        var locked = assertThrows(ApiProblems.Failure.class, () -> attempts.requireNotLocked(1, 2, 3));
        assertEquals("PICKUP_CODE_LOCKED", locked.code());
        assertDoesNotThrow(() -> attempts.requireNotLocked(1, 2, 4));

        attempts.reset(1, 2, 3);
        assertDoesNotThrow(() -> attempts.requireNotLocked(1, 2, 3));
    }

    @Test
    void countsConcurrentFailuresWithoutLostUpdates() throws Exception {
        var attempts = new PickupCodeAttempts(20, 15);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<?>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    attempts.recordFailure(1, 2, 9);
                }));
            }
            start.countDown();
            for (var future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        }
        var locked = assertThrows(ApiProblems.Failure.class, () -> attempts.requireNotLocked(1, 2, 9));
        assertEquals("PICKUP_CODE_LOCKED", locked.code());
    }
}

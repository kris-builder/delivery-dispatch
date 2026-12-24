package org.example.delivery.fulfillment;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PickupCodeAttemptsTests {
    @Test
    void concurrentRequestsCannotExceedRemainingBudget() throws Exception {
        var attempts = new PickupCodeAttempts(5, 15);
        attempts.recordFailure(1, 2, 3);
        var admitted = new AtomicInteger();
        var reservations = new CopyOnWriteArrayList<PickupCodeAttempts.Reservation>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        reservations.add(attempts.reserve(1, 2, 3));
                        admitted.incrementAndGet();
                    } catch (ApiProblems.Failure locked) {
                        assertEquals("PICKUP_CODE_LOCKED", locked.code());
                    }
                }));
            }
            for (var future : futures) future.get(5, TimeUnit.SECONDS);
        }
        assertEquals(4, admitted.get());
        for (var reservation : reservations) {
            attempts.finish(reservation, false);
        }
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

    @Test
    void fallsBackToLocalGuardWhenRedisThrowsDataAccessException() {
        StringRedisTemplate brokenRedis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new RedisConnectionFailureException("simulated redis outage");
            }

            @Override
            public Long delete(java.util.Collection<String> keys) {
                throw new RedisConnectionFailureException("simulated redis outage");
            }

            @Override
            public Boolean delete(String key) {
                throw new RedisConnectionFailureException("simulated redis outage");
            }
        };
        var attempts = new PickupCodeAttempts(brokenRedis, 3, 15, 60, "fallback-unit");
        var res = attempts.reserve(1, 2, 7);
        assertTrue(res.local());
        attempts.recordFailure(1, 2, 7);
        attempts.finish(res, false);
        attempts.recordFailure(1, 2, 7);
        attempts.recordFailure(1, 2, 7);
        assertTrue(attempts.fallbackCount() >= 4);

        var locked = assertThrows(ApiProblems.Failure.class, () -> attempts.requireNotLocked(1, 2, 7));
        assertEquals("PICKUP_CODE_LOCKED", locked.code());
    }
}

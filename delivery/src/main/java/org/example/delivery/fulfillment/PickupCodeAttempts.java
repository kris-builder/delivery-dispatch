package org.example.delivery.fulfillment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** One JVM. Pending verifications and failures share the same budget per station account. */
@Component
public class PickupCodeAttempts {
    private static final class Window {
        final Deque<Instant> failures = new ArrayDeque<>();
        int verifying;
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final int threshold;
    private final Duration window;

    PickupCodeAttempts(@Value("${delivery.pickup.code-lock-threshold:5}") int threshold,
                       @Value("${delivery.pickup.code-lock-window-minutes:15}") long windowMinutes) {
        if (threshold < 1 || windowMinutes < 1) throw new IllegalArgumentException("取件码失败阈值和窗口必须为正数");
        this.threshold = threshold;
        this.window = Duration.ofMinutes(windowMinutes);
    }

    public void requireNotLocked(long network, long station, long account) {
        check(network, station, account, false);
    }

    void reserve(long network, long station, long account) {
        check(network, station, account, true);
    }

    private void check(long network, long station, long account, boolean reserve) {
        windows.compute(key(network, station, account), (ignored, existing) -> {
            var state = existing == null ? new Window() : existing;
            prune(state.failures, Instant.now());
            if (state.failures.size() + state.verifying >= threshold) {
                throw new ApiProblems.Failure(HttpStatus.TOO_MANY_REQUESTS, "PICKUP_CODE_LOCKED",
                        "取件码核验失败次数过多，请稍后再试或联系站长人工核验。");
            }
            if (reserve) state.verifying++;
            return empty(state) ? null : state;
        });
    }

    void finish(long network, long station, long account, boolean committed) {
        windows.computeIfPresent(key(network, station, account), (ignored, state) -> {
            state.verifying--;
            if (committed) state.failures.clear();
            return empty(state) ? null : state;
        });
    }

    public void recordFailure(long network, long station, long account) {
        windows.compute(key(network, station, account), (ignored, existing) -> {
            var state = existing == null ? new Window() : existing;
            var now = Instant.now();
            prune(state.failures, now);
            if (state.failures.size() < threshold) state.failures.addLast(now);
            return state;
        });
    }

    public void reset(long network, long station, long account) {
        windows.computeIfPresent(key(network, station, account), (ignored, state) -> {
            state.failures.clear();
            return empty(state) ? null : state;
        });
    }

    private boolean empty(Window state) {
        return state.verifying == 0 && state.failures.isEmpty();
    }

    private void prune(Deque<Instant> deque, Instant now) {
        var cutoff = now.minus(window);
        while (!deque.isEmpty() && deque.peekFirst().isBefore(cutoff)) {
            deque.removeFirst();
        }
    }

    private static String key(long network, long station, long account) {
        return network + ":" + station + ":" + account;
    }
}

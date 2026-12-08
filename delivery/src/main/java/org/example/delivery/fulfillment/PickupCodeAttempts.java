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

/**
 * 取件码在线猜码纵深防御：按「网点 + 驿站 + 账号」滑动窗口累计核验失败次数，
 * 超阈值锁定一段时间。攻击者模型为恶意或被盗的驿站员工会话；站锁与码命名空间
 * 是第一层，本计数器是第二层，Sentinel pickup:verify 限流是第三层。
 * 进程内计数即可：锁定的目的是抬高在线猜码成本，重启清零不构成绕过（仍有前两层）。
 */
@Component
public class PickupCodeAttempts {
    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();
    private final int threshold;
    private final Duration window;

    PickupCodeAttempts(@Value("${delivery.pickup.code-lock-threshold:5}") int threshold,
                       @Value("${delivery.pickup.code-lock-window-minutes:15}") long windowMinutes) {
        this.threshold = threshold;
        this.window = Duration.ofMinutes(windowMinutes);
    }

    public void requireNotLocked(long network, long station, long account) {
        var deque = failures.get(key(network, station, account));
        if (deque == null) return;
        synchronized (deque) {
            prune(deque);
            if (deque.size() >= threshold) {
                throw new ApiProblems.Failure(HttpStatus.TOO_MANY_REQUESTS, "PICKUP_CODE_LOCKED",
                        "取件码核验失败次数过多，请稍后再试或联系站长人工核验。");
            }
        }
    }

    public void recordFailure(long network, long station, long account) {
        var deque = failures.computeIfAbsent(key(network, station, account), ignored -> new ArrayDeque<>());
        synchronized (deque) {
            deque.addLast(Instant.now());
            prune(deque);
        }
    }

    public void reset(long network, long station, long account) {
        failures.remove(key(network, station, account));
    }

    private void prune(Deque<Instant> deque) {
        var cutoff = Instant.now().minus(window);
        while (!deque.isEmpty() && deque.peekFirst().isBefore(cutoff)) deque.removeFirst();
    }

    private static String key(long network, long station, long account) {
        return network + ":" + station + ":" + account;
    }
}
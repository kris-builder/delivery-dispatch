package org.example.delivery.fulfillment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.example.delivery.web.ApiProblems;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Shared pickup-code brute-force guard backed by Redis Lua atomic sliding windows,
 * with automatic fallback to an in-memory per-JVM window if Redis is unavailable.
 */
@Component
public class PickupCodeAttempts {
    private static final Logger LOG = LoggerFactory.getLogger(PickupCodeAttempts.class);
    private static final long TTL_BUFFER_MILLIS = 60_000L;

    private static final DefaultRedisScript<Long> CHECK_AND_RESERVE_SCRIPT = script("""
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local cutoff = now - tonumber(ARGV[1])
            local threshold = tonumber(ARGV[2])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', '(' .. cutoff)
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            local fails = redis.call('ZCARD', KEYS[1])
            local inflight = redis.call('ZCARD', KEYS[2])
            if fails + inflight >= threshold then
              return 0
            end
            if ARGV[3] == '1' then
              redis.call('ZADD', KEYS[2], now + tonumber(ARGV[5]), ARGV[4])
              redis.call('PEXPIRE', KEYS[2], tonumber(ARGV[6]))
            end
            return 1
            """);

    private static final DefaultRedisScript<Long> FINISH_SCRIPT = script("""
            if ARGV[1] ~= '' then
              redis.call('ZREM', KEYS[2], ARGV[1])
              if redis.call('ZCARD', KEYS[2]) == 0 then
                redis.call('DEL', KEYS[2])
              end
            end
            if ARGV[2] == '1' then
              redis.call('DEL', KEYS[1])
            end
            return 1
            """);

    private static final DefaultRedisScript<Long> RECORD_FAILURE_SCRIPT = script("""
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local cutoff = now - tonumber(ARGV[1])
            local threshold = tonumber(ARGV[2])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', '(' .. cutoff)
            local count = redis.call('ZCARD', KEYS[1])
            if count < threshold then
              redis.call('ZADD', KEYS[1], now, ARGV[3])
              count = count + 1
            end
            redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[4]))
            return count
            """);

    private static final class Window {
        final Deque<Instant> failures = new ArrayDeque<>();
        int verifying;
    }

    public record Reservation(long network, long station, long account, String token, boolean local) {}

    private final StringRedisTemplate redis;
    private final String prefix;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final LongAdder fallbacks = new LongAdder();
    private final int threshold;
    private final Duration window;
    private final Duration reserveTtl;

    @Autowired
    PickupCodeAttempts(ObjectProvider<StringRedisTemplate> redisProvider,
                       @Value("${delivery.pickup.code-lock-threshold:5}") int threshold,
                       @Value("${delivery.pickup.code-lock-window-minutes:15}") long windowMinutes,
                       @Value("${delivery.pickup.code-reserve-ttl-seconds:60}") long reserveTtlSeconds,
                       @Value("${delivery.cache.namespace:}") String namespace) {
        this(redisProvider.getIfAvailable(), threshold, windowMinutes, reserveTtlSeconds, namespace);
    }

    PickupCodeAttempts(int threshold, long windowMinutes) {
        this((StringRedisTemplate) null, threshold, windowMinutes, 60L, "");
    }

    public PickupCodeAttempts(StringRedisTemplate redis, int threshold, long windowMinutes,
                              long reserveTtlSeconds, String namespace) {
        if (threshold < 1 || windowMinutes < 1 || reserveTtlSeconds < 1) {
            throw new IllegalArgumentException("取件码失败阈值、窗口和预占超时必须为正数");
        }
        this.redis = redis;
        this.threshold = threshold;
        this.window = Duration.ofMinutes(windowMinutes);
        this.reserveTtl = Duration.ofSeconds(reserveTtlSeconds);
        String cleanNamespace = namespace == null ? "" : namespace.strip();
        this.prefix = "delivery:pickup:v1:" + (cleanNamespace.isEmpty() ? "" : cleanNamespace + ":");
    }

    public void requireNotLocked(long network, long station, long account) {
        if (redis != null) {
            try {
                Long allowed = redis.execute(CHECK_AND_RESERVE_SCRIPT, keys(network, station, account),
                        Long.toString(window.toMillis()), Integer.toString(threshold),
                        "0", "", "0", "0");
                if (Long.valueOf(0L).equals(allowed)) {
                    throw locked();
                }
                if (Long.valueOf(1L).equals(allowed)) {
                    return;
                }
                recordNullFallback();
            } catch (DataAccessException unavailable) {
                recordFallback(unavailable);
            }
        }
        checkLocal(network, station, account, false);
    }

    public Reservation reserve(long network, long station, long account) {
        if (redis != null) {
            String token = UUID.randomUUID().toString();
            try {
                Long allowed = redis.execute(CHECK_AND_RESERVE_SCRIPT, keys(network, station, account),
                        Long.toString(window.toMillis()), Integer.toString(threshold),
                        "1", token, Long.toString(reserveTtl.toMillis()),
                        Long.toString(reserveTtl.toMillis() + TTL_BUFFER_MILLIS));
                if (Long.valueOf(0L).equals(allowed)) {
                    throw locked();
                }
                if (Long.valueOf(1L).equals(allowed)) {
                    return new Reservation(network, station, account, token, false);
                }
                recordNullFallback();
            } catch (DataAccessException unavailable) {
                recordFallback(unavailable);
            }
        }
        checkLocal(network, station, account, true);
        return new Reservation(network, station, account, null, true);
    }

    public void finish(Reservation reservation, boolean committed) {
        if (reservation == null) {
            return;
        }
        if (reservation.local()) {
            finishLocal(reservation.network(), reservation.station(), reservation.account(), committed);
            if (committed && redis != null) {
                try {
                    redis.delete(failKey(reservation.network(), reservation.station(), reservation.account()));
                } catch (DataAccessException ignored) {
                    // Best-effort cleanup of pre-outage shared failures if Redis recovered.
                }
            }
            return;
        }
        if (redis != null) {
            try {
                redis.execute(FINISH_SCRIPT, keys(reservation.network(), reservation.station(), reservation.account()),
                        reservation.token() == null ? "" : reservation.token(), committed ? "1" : "0");
                if (committed) {
                    resetLocal(reservation.network(), reservation.station(), reservation.account());
                }
                return;
            } catch (DataAccessException unavailable) {
                recordFallback(unavailable);
            }
        }
        if (committed) {
            resetLocal(reservation.network(), reservation.station(), reservation.account());
        }
    }

    public void recordFailure(long network, long station, long account) {
        if (redis != null) {
            try {
                Long count = redis.execute(RECORD_FAILURE_SCRIPT, List.of(failKey(network, station, account)),
                        Long.toString(window.toMillis()), Integer.toString(threshold),
                        UUID.randomUUID().toString(), Long.toString(window.toMillis() + TTL_BUFFER_MILLIS));
                if (count != null) {
                    return;
                }
                recordNullFallback();
            } catch (DataAccessException unavailable) {
                recordFallback(unavailable);
            }
        }
        recordFailureLocal(network, station, account);
    }

    public void reset(long network, long station, long account) {
        resetLocal(network, station, account);
        if (redis != null) {
            try {
                redis.delete(keys(network, station, account));
            } catch (DataAccessException unavailable) {
                recordFallback(unavailable);
            }
        }
    }

    public long fallbackCount() {
        return fallbacks.sum();
    }

    private void checkLocal(long network, long station, long account, boolean reserve) {
        windows.compute(key(network, station, account), (ignored, existing) -> {
            var state = existing == null ? new Window() : existing;
            prune(state.failures, Instant.now());
            if (state.failures.size() + state.verifying >= threshold) {
                throw locked();
            }
            if (reserve) {
                state.verifying++;
            }
            return empty(state) ? null : state;
        });
    }

    private void finishLocal(long network, long station, long account, boolean committed) {
        windows.computeIfPresent(key(network, station, account), (ignored, state) -> {
            if (state.verifying > 0) {
                state.verifying--;
            }
            if (committed) {
                state.failures.clear();
            }
            return empty(state) ? null : state;
        });
    }

    private void recordFailureLocal(long network, long station, long account) {
        windows.compute(key(network, station, account), (ignored, existing) -> {
            var state = existing == null ? new Window() : existing;
            var now = Instant.now();
            prune(state.failures, now);
            if (state.failures.size() < threshold) {
                state.failures.addLast(now);
            }
            return state;
        });
    }

    private void resetLocal(long network, long station, long account) {
        windows.computeIfPresent(key(network, station, account), (ignored, state) -> {
            state.failures.clear();
            return empty(state) ? null : state;
        });
    }

    private void recordFallback(DataAccessException unavailable) {
        fallbacks.increment();
        LOG.warn("Redis unavailable for pickup-code guard; falling back to local window ({})",
                unavailable.getClass().getSimpleName());
    }

    private void recordNullFallback() {
        fallbacks.increment();
        LOG.warn("Redis script returned null for pickup-code guard; falling back to local window");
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

    private List<String> keys(long network, long station, long account) {
        return List.of(failKey(network, station, account), inflightKey(network, station, account));
    }

    private String failKey(long network, long station, long account) {
        return prefix + "attempts:{" + key(network, station, account) + "}:fail";
    }

    private String inflightKey(long network, long station, long account) {
        return prefix + "attempts:{" + key(network, station, account) + "}:inflight";
    }

    private static String key(long network, long station, long account) {
        return network + ":" + station + ":" + account;
    }

    private static ApiProblems.Failure locked() {
        return new ApiProblems.Failure(HttpStatus.TOO_MANY_REQUESTS, "PICKUP_CODE_LOCKED",
                "取件码核验失败次数过多，请稍后再试或联系站长人工核验。");
    }

    private static DefaultRedisScript<Long> script(String lua) {
        var script = new DefaultRedisScript<Long>();
        script.setScriptText(lua);
        script.setResultType(Long.class);
        return script;
    }
}

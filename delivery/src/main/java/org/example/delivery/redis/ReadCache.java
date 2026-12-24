package org.example.delivery.redis;

import java.time.Duration;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
public class ReadCache {
    private static final String EMPTY = "";

    private final String prefix;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean enabled;

    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder bypasses = new LongAdder();

    @Autowired
    public ReadCache(StringRedisTemplate redis, ObjectMapper json,
                     @Value("${delivery.cache.namespace:}") String namespace,
                     @Value("${delivery.cache.enabled:true}") boolean enabled) {
        this.prefix = "delivery:read:v1:" + (namespace.isBlank() ? "" : namespace + ":");
        this.redis = redis;
        this.json = json;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long hitCount() {
        return hits.sum();
    }

    public long missCount() {
        return misses.sum();
    }

    public long bypassCount() {
        return bypasses.sum();
    }

    public String scope(String resource) {
        if (!enabled) {
            return null;
        }
        try {
            String generation = redis.opsForValue().get(prefix + resource + ":generation");
            return prefix + resource + ":" + (generation == null ? "initial" : generation) + ":";
        } catch (DataAccessException unavailable) {
            return null;
        }
    }

    public <T> Optional<T> read(String scope, String suffix, TypeReference<T> type,
                                Supplier<Optional<T>> source, Predicate<T> empty) {
        if (!enabled || scope == null) {
            bypasses.increment();
            return source.get();
        }
        String key = scope + suffix;
        try {
            String value = redis.opsForValue().get(key);
            if (value != null) {
                Optional<T> cached = EMPTY.equals(value) ? Optional.empty() : Optional.of(json.readValue(value, type));
                hits.increment();
                return cached;
            }
        } catch (DataAccessException unavailable) {
            bypasses.increment();
            return source.get();
        } catch (JacksonException malformed) {
            // Replace an unreadable entry with the current source value.
        }
        misses.increment();
        Optional<T> value = source.get();
        try {
            boolean shortLived = value.isEmpty() || value.filter(empty).isPresent();
            int seconds = shortLived ? 8 + ThreadLocalRandom.current().nextInt(5)
                    : 45 + ThreadLocalRandom.current().nextInt(21);
            redis.opsForValue().set(key, value.map(json::writeValueAsString).orElse(EMPTY), Duration.ofSeconds(seconds));
        } catch (DataAccessException | JacksonException ignored) {
            // The source response is available even when Redis cannot be populated.
        }
        return value;
    }

    public void invalidateAfterCommit(String resource) {
        if (!enabled) {
            return;
        }
        for (var synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            if (synchronization instanceof CacheInvalidation invalidation) {
                invalidation.resources.add(resource);
                return;
            }
        }
        var invalidation = new CacheInvalidation();
        invalidation.resources.add(resource);
        TransactionSynchronizationManager.registerSynchronization(invalidation);
    }

    private final class CacheInvalidation implements TransactionSynchronization {
        private final Set<String> resources = new HashSet<>();

        @Override
        public void afterCommit() {
            try {
                // Rotate namespaces so racing readers can only refill old keys. Pipeline batch writes.
                var serializer = redis.getStringSerializer();
                byte[] token = serializer.serialize(UUID.randomUUID().toString());
                redis.executePipelined((RedisCallback<Object>) connection -> {
                    for (String resource : resources) {
                        byte[] key = serializer.serialize(prefix + resource + ":generation");
                        connection.stringCommands().pSetEx(key, Duration.ofMinutes(5).toMillis(), token);
                    }
                    return null;
                });
            } catch (DataAccessException ignored) {
                // Keys also expire if Redis is unavailable during the commit callback.
            }
        }
    }
}

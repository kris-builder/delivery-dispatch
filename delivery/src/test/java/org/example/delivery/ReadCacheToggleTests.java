package org.example.delivery;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.delivery.redis.ReadCache;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReadCacheToggleTests {
    @Test
    void disabledCacheBypassesRedisCompletelyAndTracksBypasses() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ReadCache cache = new ReadCache(redis, new ObjectMapper(), "test", false);
        assertFalse(cache.isEnabled());
        assertNull(cache.scope("areas:1"));

        AtomicInteger dbCalls = new AtomicInteger();
        var first = cache.read(cache.scope("areas:1"), "list:1:20", new TypeReference<String>() {},
                () -> {
                    dbCalls.incrementAndGet();
                    return Optional.of("ok");
                }, String::isEmpty);
        var second = cache.read("forced-scope:", "list:1:20", new TypeReference<String>() {},
                () -> {
                    dbCalls.incrementAndGet();
                    return Optional.of("ok");
                }, String::isEmpty);

        assertEquals(Optional.of("ok"), first);
        assertEquals(Optional.of("ok"), second);
        assertEquals(2, dbCalls.get());
        assertEquals(0L, cache.hitCount());
        assertEquals(0L, cache.missCount());
        assertEquals(2L, cache.bypassCount());
        cache.invalidateAfterCommit("areas:1");
        verify(redis, never()).opsForValue();
        verify(redis, never()).executePipelined(any(org.springframework.data.redis.core.RedisCallback.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void enabledCacheCountsMissThenHit() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("delivery:read:v1:test:areas:1:generation")).thenReturn(null);
        when(ops.get("delivery:read:v1:test:areas:1:initial:list:1:20")).thenReturn(null, "\"cached\"");

        ReadCache cache = new ReadCache(redis, new ObjectMapper(), "test", true);
        assertTrue(cache.isEnabled());
        String scope = cache.scope("areas:1");
        assertEquals("delivery:read:v1:test:areas:1:initial:", scope);

        AtomicInteger dbCalls = new AtomicInteger();
        var miss = cache.read(scope, "list:1:20", new TypeReference<String>() {}, () -> {
            dbCalls.incrementAndGet();
            return Optional.of("cached");
        }, String::isEmpty);
        var hit = cache.read(scope, "list:1:20", new TypeReference<String>() {}, () -> {
            dbCalls.incrementAndGet();
            return Optional.of("fresh");
        }, String::isEmpty);

        assertEquals(Optional.of("cached"), miss);
        assertEquals(Optional.of("cached"), hit);
        assertEquals(1, dbCalls.get());
        assertEquals(1L, cache.missCount());
        assertEquals(1L, cache.hitCount());
        assertEquals(0L, cache.bypassCount());
        verify(ops).set(anyString(), anyString(), any(java.time.Duration.class));
    }
}

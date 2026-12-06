package org.example.delivery.redis;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.example.delivery.web.ApiProblems;
import org.redisson.Redisson;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.config.Config;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class DistributedLockService {
    private final ObjectProvider<RedissonClient> client;

    DistributedLockService(ObjectProvider<RedissonClient> client) {
        this.client = client;
    }

    public <T> T withLock(String key, Duration waitTime, Supplier<T> operation) {
        return withLock(key, waitTime, null, operation);
    }

    public <T> T withLock(String key, Duration waitTime, Duration leaseTime, Supplier<T> operation) {
        RedissonClient redis = client.getIfAvailable();
        if (redis == null) {
            return operation.get();
        }
        RLock lock;
        boolean acquired;
        try {
            lock = redis.getLock("delivery:lock:" + key);
            // A null lease uses Redisson's watchdog for transactions of variable duration.
            acquired = lock.tryLock(waitTime.toMillis(), leaseTime == null ? -1 : leaseTime.toMillis(),
                    TimeUnit.MILLISECONDS);
        } catch (RedisException unavailable) {
            return operation.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw busy();
        }
        if (!acquired) {
            throw busy();
        }
        try {
            return operation.get();
        } finally {
            try {
                // RLock checks the client's thread identity atomically on the Redis server.
                lock.unlock();
            } catch (IllegalMonitorStateException | RedisException ignored) {
                // An expired or unreachable lock cannot undo a completed MySQL transaction.
            }
        }
    }

    private static ApiProblems.Failure busy() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "OPERATION_IN_PROGRESS", "操作正在处理中，请使用原幂等键重试。");
    }
}

@Configuration(proxyBeanMethods = false)
class DistributedLockConfiguration {
    @Bean(destroyMethod = "shutdown")
    @Lazy
    @ConditionalOnProperty(name = "delivery.redis.distributed-lock.enabled", matchIfMissing = true)
    RedissonClient deliveryRedisson(DataRedisProperties properties) {
        var config = new Config().setLazyInitialization(true);
        URI url = properties.getUrl() == null || properties.getUrl().isBlank() ? null : URI.create(properties.getUrl());
        String host = url == null ? properties.getHost() : url.getHost();
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        int port = url == null ? properties.getPort() : url.getPort() < 0 ? 6379 : url.getPort();
        boolean ssl = properties.getSsl().isEnabled() || url != null && "rediss".equals(url.getScheme());
        var server = config.useSingleServer().setAddress((ssl ? "rediss://" : "redis://") + host + ":" + port)
                .setDatabase(properties.getDatabase()).setRetryAttempts(0);
        if (properties.getTimeout() != null) {
            server.setTimeout(Math.toIntExact(properties.getTimeout().toMillis()));
        }
        if (properties.getConnectTimeout() != null) {
            server.setConnectTimeout(Math.toIntExact(properties.getConnectTimeout().toMillis()));
        }
        String username = properties.getUsername();
        String password = properties.getPassword();
        if (url != null && url.getUserInfo() != null) {
            String[] credentials = url.getUserInfo().split(":", 2);
            username = credentials.length == 2 ? credentials[0] : null;
            password = credentials[credentials.length - 1];
        }
        if (username != null && !username.isBlank()) {
            server.setUsername(username);
        }
        if (password != null && !password.isEmpty()) {
            server.setPassword(password);
        }
        return Redisson.create(config);
    }
}

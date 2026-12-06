package org.example.delivery.governance;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ExecutorConfig {
    @Bean(destroyMethod = "")
    GovernanceExecutor batchInboundExecutor() {
        return new GovernanceExecutor("batch-inbound-", 4, 8, 128, new ThreadPoolExecutor.CallerRunsPolicy());
    }

    @Bean(destroyMethod = "")
    GovernanceExecutor externalWebhookExecutor() {
        return new GovernanceExecutor("ext-webhook-", 2, 4, 256, new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean(destroyMethod = "")
    GovernanceExecutor crossLanguageExecutor() {
        return new GovernanceExecutor("cross-lang-", 2, 4, 64, new ThreadPoolExecutor.AbortPolicy());
    }

    static final class GovernanceExecutor extends ThreadPoolExecutor {
        private final int queueCapacity;
        private final AtomicLong rejected = new AtomicLong();

        GovernanceExecutor(String prefix, int core, int max, int capacity, RejectedExecutionHandler policy) {
            super(core, max, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                    Thread.ofPlatform().daemon().name(prefix, 1).factory(), policy);
            this.queueCapacity = capacity;
            setRejectedExecutionHandler((task, executor) -> {
                rejected.incrementAndGet();
                policy.rejectedExecution(task, executor);
            });
        }

        @Override
        public void execute(Runnable task) {
            Objects.requireNonNull(task);
            var captured = MDC.getCopyOfContextMap();
            super.execute(() -> {
                var previous = MDC.getCopyOfContextMap();
                try {
                    restore(captured);
                    task.run();
                } finally {
                    restore(previous);
                }
            });
        }

        private static void restore(Map<String, String> context) {
            if (context == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(context);
            }
        }

        GovernanceMetricsController.Pool snapshot(String name) {
            return new GovernanceMetricsController.Pool(name, getCorePoolSize(), getMaximumPoolSize(),
                    getActiveCount(), getPoolSize(), getQueue().size(),
                    queueCapacity, getCompletedTaskCount(), rejected.get());
        }

        @PreDestroy
        void stop() {
            shutdown();
            try {
                if (!awaitTermination(5, TimeUnit.SECONDS)) {
                    shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}

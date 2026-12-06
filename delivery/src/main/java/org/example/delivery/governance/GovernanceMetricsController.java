package org.example.delivery.governance;

import java.util.List;
import java.util.Map;

import org.example.delivery.governance.ExecutorConfig.GovernanceExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class GovernanceMetricsController {
    private final Map<String, GovernanceExecutor> executors;
    private final SentinelConfig sentinel;

    GovernanceMetricsController(Map<String, GovernanceExecutor> executors, SentinelConfig sentinel) {
        this.executors = executors;
        this.sentinel = sentinel;
    }

    @GetMapping("/api/v1/staff/governance/metrics")
    Metrics metrics() {
        return new Metrics(executors.entrySet().stream().map(e -> e.getValue().snapshot(e.getKey())).toList(),
                sentinel.snapshots());
    }

    record Metrics(List<Pool> threadPools, List<SentinelConfig.ResourceSnapshot> sentinelResources) {}

    record Pool(String poolName, int corePoolSize, int maxPoolSize, int activeCount, int poolSize,
                int queueSize, int queueCapacity, long completedTaskCount, long rejectedCount) {}
}

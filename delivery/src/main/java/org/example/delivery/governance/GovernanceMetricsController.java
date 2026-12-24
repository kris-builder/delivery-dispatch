package org.example.delivery.governance;

import java.util.List;
import java.util.Map;

import org.example.delivery.governance.ExecutorConfig.GovernanceExecutor;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class GovernanceMetricsController {
    private final Map<String, GovernanceExecutor> executors;
    private final SentinelConfig sentinel;
    private final BusinessMetrics businessMetrics;
    private final OutboxRelay outboxRelay;

    GovernanceMetricsController(Map<String, GovernanceExecutor> executors, SentinelConfig sentinel,
                                BusinessMetrics businessMetrics, OutboxRelay outboxRelay) {
        this.executors = executors;
        this.sentinel = sentinel;
        this.businessMetrics = businessMetrics;
        this.outboxRelay = outboxRelay;
    }

    @GetMapping("/api/v1/staff/governance/metrics")
    Metrics metrics() {
        return new Metrics(executors.entrySet().stream().map(e -> e.getValue().snapshot(e.getKey())).toList(),
                sentinel.snapshots());
    }

    @GetMapping("/api/v1/staff/governance/observability")
    Observability observability(@AuthenticationPrincipal EmployeePrincipal employee) {
        if (employee == null || employee.unitId() != employee.networkId()
                || !"NETWORK_DISPATCHER".equals(employee.role())) {
            throw new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "仅网点调度员可查看业务监控面板。");
        }
        return new Observability(
                businessMetrics.snapshotForNetwork(employee.unitId(), outboxRelay.isPaused(),
                        outboxRelay.isFaultDemoAllowed()),
                executors.entrySet().stream().map(e -> e.getValue().snapshot(e.getKey())).toList(),
                sentinel.snapshots());
    }

    record Metrics(List<Pool> threadPools, List<SentinelConfig.ResourceSnapshot> sentinelResources) {}

    record Observability(BusinessMetrics.BusinessSnapshot business, List<Pool> threadPools,
                         List<SentinelConfig.ResourceSnapshot> sentinelResources) {}

    record Pool(String poolName, int corePoolSize, int maxPoolSize, int activeCount, int poolSize,
                int queueSize, int queueCapacity, long completedTaskCount, long rejectedCount) {}
}

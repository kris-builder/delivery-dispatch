package org.example.delivery.settlement;

import org.example.delivery.time.BeijingTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * T+1 settlement reconciliation job.
 *
 * <p>Current implementation executes via Spring {@link Scheduled} in-process (Beijing time, disabled by default)
 * using {@code delivery.settlement.reconcile-schedule.*} while remaining backward-compatible with legacy
 * {@code delivery.xxl-job.*} properties. {@link #runTPlusOne()} stays the idempotent entry point for future
 * external XXL-JOB executor integration (ADR-047 target architecture).
 */
@Component
public class SettlementReconcileJob {
    private final SettlementReconcileService service;
    private final JdbcClient jdbc;
    private final boolean enabled;

    SettlementReconcileJob(SettlementReconcileService service, JdbcClient jdbc,
            @Value("${delivery.settlement.reconcile-schedule.enabled:${delivery.xxl-job.enabled:false}}") boolean enabled) {
        this.service = service;
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    public boolean isScheduleEnabled() {
        return enabled;
    }

    // An XXL-JOB adapter can invoke this exact idempotent entry point when the external executor is integrated.
    public void runTPlusOne() {
        var day = BeijingTime.now().toLocalDate().minusDays(1);
        var networks = jdbc.sql("SELECT id FROM org_unit WHERE kind = 'NETWORK' ORDER BY id")
                .query(Long.class).list();
        for (long network : networks) {
            service.reconcile(network, day, true);
        }
    }

    @Scheduled(cron = "${delivery.settlement.reconcile-schedule.cron:${delivery.xxl-job.cron:0 0 2 * * *}}",
            zone = "Asia/Shanghai")
    void scheduledReconciliation() {
        if (enabled) {
            runTPlusOne();
        }
    }
}

class ReconcileScheduleEnabledCondition implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        var env = context.getEnvironment();
        Boolean primary = env.getProperty("delivery.settlement.reconcile-schedule.enabled", Boolean.class);
        if (primary != null) {
            return primary;
        }
        return Boolean.TRUE.equals(env.getProperty("delivery.xxl-job.enabled", Boolean.class));
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Conditional(ReconcileScheduleEnabledCondition.class)
class SettlementSchedulingConfiguration {}

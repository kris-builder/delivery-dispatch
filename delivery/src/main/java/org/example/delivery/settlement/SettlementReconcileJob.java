package org.example.delivery.settlement;

import org.example.delivery.time.BeijingTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SettlementReconcileJob {
    private final SettlementReconcileService service;
    private final JdbcClient jdbc;
    private final boolean enabled;

    SettlementReconcileJob(SettlementReconcileService service, JdbcClient jdbc,
            @Value("${delivery.xxl-job.enabled:false}") boolean enabled) {
        this.service = service;
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    // An XXL-JOB adapter can invoke the same entry point when the executor library is integrated.
    public void runTPlusOne() {
        var day = BeijingTime.now().toLocalDate().minusDays(1);
        var networks = jdbc.sql("SELECT id FROM org_unit WHERE kind = 'NETWORK' ORDER BY id")
                .query(Long.class).list();
        for (long network : networks) {
            service.reconcile(network, day, true);
        }
    }

    @Scheduled(cron = "${delivery.xxl-job.cron:0 0 2 * * *}", zone = "Asia/Shanghai")
    void scheduledReconciliation() {
        if (enabled) {
            runTPlusOne();
        }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "delivery.xxl-job.enabled", havingValue = "true")
class SettlementSchedulingConfiguration {}

package org.example.delivery.settlement;

import java.time.LocalDate;
import java.util.List;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SettlementReconcileJobTests {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(SettlementSchedulingConfiguration.class);

    @Test
    void schedulingConfigurationDisabledByDefaultAndSupportsPrimaryAndLegacyKeys() {
        contextRunner.run(context -> assertFalse(context.containsBean("settlementSchedulingConfiguration")));

        contextRunner.withPropertyValues("delivery.settlement.reconcile-schedule.enabled=true")
                .run(context -> assertTrue(context.containsBean("settlementSchedulingConfiguration")));

        contextRunner.withPropertyValues("delivery.xxl-job.enabled=true")
                .run(context -> assertTrue(context.containsBean("settlementSchedulingConfiguration")));

        // Explicit false on primary overrides legacy true
        contextRunner.withPropertyValues(
                        "delivery.settlement.reconcile-schedule.enabled=false",
                        "delivery.xxl-job.enabled=true")
                .run(context -> assertFalse(context.containsBean("settlementSchedulingConfiguration")));
    }

    @Test
    void scheduledMethodUsesAsiaShanghaiTimezoneAndRunsOnceWhenEnabled() throws Exception {
        var method = SettlementReconcileJob.class.getDeclaredMethod("scheduledReconciliation");
        Scheduled scheduled = method.getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals("Asia/Shanghai", scheduled.zone());
        assertTrue(scheduled.cron().contains("delivery.settlement.reconcile-schedule.cron"));
        assertTrue(scheduled.cron().contains("delivery.xxl-job.cron"));

        SettlementReconcileService service = mock(SettlementReconcileService.class);
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<Long> querySpec = mock(JdbcClient.MappedQuerySpec.class);
        when(jdbc.sql("SELECT id FROM org_unit WHERE kind = 'NETWORK' ORDER BY id")).thenReturn(spec);
        when(spec.query(Long.class)).thenReturn(querySpec);
        when(querySpec.list()).thenReturn(List.of(1L, 2L));

        LocalDate yesterday = BeijingTime.now().toLocalDate().minusDays(1);

        var disabledJob = new SettlementReconcileJob(service, jdbc, false);
        assertFalse(disabledJob.isScheduleEnabled());
        disabledJob.scheduledReconciliation();
        verify(service, times(0)).reconcile(1L, yesterday, true);

        var enabledJob = new SettlementReconcileJob(service, jdbc, true);
        assertTrue(enabledJob.isScheduleEnabled());
        enabledJob.scheduledReconciliation();
        verify(service, times(1)).reconcile(1L, yesterday, true);
        verify(service, times(1)).reconcile(2L, yesterday, true);
    }
}

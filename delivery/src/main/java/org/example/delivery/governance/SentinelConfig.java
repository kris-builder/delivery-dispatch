package org.example.delivery.governance;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
public class SentinelConfig implements WebMvcConfigurer {
    private final Environment environment;
    private final ObjectMapper json;
    private final Map<String, Counters> resources = new LinkedHashMap<>();

    SentinelConfig(Environment environment, ObjectMapper json) {
        this.environment = environment;
        this.json = json;
    }

    @PostConstruct
    void rules() {
        var flows = new ArrayList<FlowRule>();
        var breakers = new ArrayList<DegradeRule>();
        for (String resource : List.of("inbound:scan", "tracking:recipient", "webhook:intercept",
                "settlement:query", "ai:support", "eta:amap", "pickup:verify")) {
            resources.put(resource, new Counters());
            String prefix = "delivery.sentinel." + resource.replace(':', '-') + ".";
            flows.add(new FlowRule(resource).setGrade(RuleConstant.FLOW_GRADE_QPS)
                    .setCount(environment.getProperty(prefix + "qps", Double.class, 100.0)));
            breakers.add(new DegradeRule(resource)
                    .setGrade(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO)
                    .setCount(environment.getProperty(prefix + "error-ratio", Double.class, 0.5))
                    .setMinRequestAmount(environment.getProperty(prefix + "min-requests", Integer.class, 10))
                    .setStatIntervalMs(environment.getProperty(prefix + "stat-interval-ms", Integer.class, 10000))
                    .setTimeWindow(environment.getProperty(prefix + "time-window-seconds", Integer.class, 10)));
        }
        FlowRuleManager.loadRules(flows);
        DegradeRuleManager.loadRules(breakers);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        protect(registry, "inbound:scan", List.of("POST"), "/api/v1/staff/inbound-batches/*/receipts",
                "/api/v1/staff/scan-events/batch-sync", "/api/v1/staff/delivery-signoffs/batch",
                "/api/v1/staff/delivery-failures/batch");
        protect(registry, "tracking:recipient", List.of("GET"), "/api/v1/me/parcels", "/api/v1/me/parcels/*");
        protect(registry, "webhook:intercept", List.of("POST"), "/api/v1/integrations/ecommerce/intercepts");
        protect(registry, "settlement:query", List.of("GET", "POST"), "/api/v1/staff/settlement/**");
        protect(registry, "pickup:verify", List.of("POST"), "/api/v1/staff/pickup-stations/*/pickup-confirmations");
    }

    private void protect(InterceptorRegistry registry, String resource, List<String> methods, String... paths) {
        registry.addInterceptor(new SentinelGuardInterceptor(resource, methods, resources.get(resource), json))
                .addPathPatterns(paths);
    }

    @Override
    public void extendHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
        // MVC can resolve a storage failure to a 500 before invoking afterCompletion with a null exception.
        resolvers.addFirst((request, response, handler, failure) -> {
            request.setAttribute(SentinelGuardInterceptor.FAILURE, failure);
            return null;
        });
    }

    List<ResourceSnapshot> snapshots() {
        return resources.entrySet().stream().map(e -> new ResourceSnapshot(e.getKey(), e.getValue().passed.sum(),
                e.getValue().blocked.sum(), e.getValue().degraded.sum())).toList();
    }

    public void recordPassed(String resource) {
        resources.get(resource).passed.increment();
    }

    public void recordBlocked(String resource) {
        resources.get(resource).blocked.increment();
    }

    public void recordDegraded(String resource) {
        resources.get(resource).degraded.increment();
    }

    static final class Counters {
        final LongAdder passed = new LongAdder();
        final LongAdder blocked = new LongAdder();
        final LongAdder degraded = new LongAdder();
    }

    record ResourceSnapshot(String resource, long passedCount, long blockedCount, long degradedCount) {}
}

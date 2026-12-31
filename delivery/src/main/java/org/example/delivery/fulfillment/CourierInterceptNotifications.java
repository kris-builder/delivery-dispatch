package org.example.delivery.fulfillment;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;

import jakarta.servlet.http.HttpSession;
import org.example.delivery.identity.EmployeeAccounts;
import org.example.delivery.identity.EmployeePrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
class CourierInterceptNotifications {
    private static final Logger LOG = LoggerFactory.getLogger(CourierInterceptNotifications.class);
    private static final long STREAM_TIMEOUT_MS = 45_000;
    private static final String OPEN_FOR_COURIER = """
            FROM parcel p JOIN issue_case e ON e.reported_parcel_id=p.id AND e.network_id=p.network_id
            WHERE p.network_id=:network AND p.holder_kind='WORKER' AND p.holder_employee_id=:worker
              AND e.category='INTERCEPT' AND e.status='OPEN' AND e.kind IN ('INTERCEPT_REFUND','REROUTE_REQUEST')
            """;

    private final Set<Subscription> subscribers = ConcurrentHashMap.newKeySet();
    // Slow or unavailable browsers must not delay webhook responses. Reconnect always reloads MySQL.
    private final ThreadPoolExecutor notifications;
    private final JdbcClient jdbc;
    private final CourierPickups pickups;
    private final EmployeeAccounts accounts;

    CourierInterceptNotifications(JdbcClient jdbc, CourierPickups pickups, EmployeeAccounts accounts,
            @Qualifier("externalWebhookExecutor") ThreadPoolExecutor notifications) {
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.pickups = pickups;
        this.accounts = accounts;
    }

    List<Task> tasks(EmployeePrincipal employee) {
        long worker = pickups.requireNetworkCourier(employee);
        return jdbc.sql("SELECT e.id, p.waybill_no, e.kind " + OPEN_FOR_COURIER + " ORDER BY e.id")
                .param("network", employee.networkId()).param("worker", worker)
                .query((row, index) -> new Task(Long.toString(row.getLong("id")),
                        row.getString("waybill_no"), ExternalIntercepts.Kind.valueOf(row.getString("kind"))))
                .list();
    }

    SseEmitter subscribe(EmployeePrincipal employee, HttpSession session) throws IOException {
        pickups.requireNetworkCourier(employee);
        var emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        var subscription = new Subscription(employee, session, session.getId(), emitter);
        emitter.onCompletion(() -> subscribers.remove(subscription));
        emitter.onError(error -> subscribers.remove(subscription));
        emitter.onTimeout(() -> close(subscription));
        // Queue the opening frame first so any concurrent refresh follows it.
        emitter.send(SseEmitter.event().comment("connected").reconnectTime(2000));
        subscribers.add(subscription);
        return emitter;
    }

    @TransactionalEventListener
    void afterCommit(Changed event) {
        try {
            notifications.execute(() -> notifyHolder(event));
        } catch (RejectedExecutionException unavailable) {
            LOG.warn("Courier intercept notification queue unavailable");
        }
    }

    private void notifyHolder(Changed event) {
        try {
            var candidates = subscribers.stream()
                    .filter(s -> s.employee().networkId() == event.network()
                            && java.util.Objects.equals(s.employee().workerEmployeeId(), event.worker()))
                    .toList();
            if (candidates.isEmpty() || !stillOpen(event)) return;

            for (var subscription : candidates) {
                if (!currentSession(subscription)) {
                    close(subscription);
                    continue;
                }
                try {
                    subscription.emitter().send(SseEmitter.event().name("refresh").data("reload"));
                } catch (IOException ex) {
                    // The servlet container finishes the failed write via async dispatch.
                    subscribers.remove(subscription);
                } catch (IllegalStateException ex) {
                    close(subscription);
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("Could not notify the courier of an intercept change", ex);
        }
    }

    private boolean stillOpen(Changed event) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 " + OPEN_FOR_COURIER + " AND e.id=:exception)")
                .param("network", event.network()).param("worker", event.worker())
                .param("exception", event.exceptionId()).query(Boolean.class).single();
    }

    private boolean currentSession(Subscription subscription) {
        try {
            var session = subscription.session();
            var context = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            if (!subscription.sessionId().equals(session.getId()) || !(context instanceof SecurityContext security)
                    || security.getAuthentication() == null
                    || !subscription.employee().equals(security.getAuthentication().getPrincipal())
                    || !accounts.isCurrent(subscription.employee())) return false;
            pickups.requireNetworkCourier(subscription.employee());
            return true;
        } catch (IllegalStateException | SecurityException ex) {
            return false;
        }
    }

    private void close(Subscription subscription) {
        subscribers.remove(subscription);
        subscription.emitter().complete();
    }

    // Release live requests before Tomcat waits for them during graceful shutdown.
    @EventListener(ContextClosedEvent.class)
    void shutdown() {
        subscribers.forEach(this::close);
    }

    record Changed(long network, long worker, long exceptionId) {}
    record Task(String exceptionId, String waybillNo, ExternalIntercepts.Kind kind) {}
    private record Subscription(EmployeePrincipal employee, HttpSession session, String sessionId, SseEmitter emitter) {}
}

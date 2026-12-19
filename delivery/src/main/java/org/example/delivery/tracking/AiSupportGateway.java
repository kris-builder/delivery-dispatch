package org.example.delivery.tracking;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.alibaba.csp.sentinel.AsyncEntry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import jakarta.annotation.PreDestroy;
import org.example.delivery.governance.SentinelConfig;
import org.example.delivery.governance.TraceContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

@Service
class AiSupportGateway {
    private static final String RESOURCE = "ai:support";
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final Pattern PHONE_OR_LINK = Pattern.compile(
            "(?i)(?<![0-9])(?:\\+86[ -]?)?1[0-9]{10}(?![0-9])|https?://[^\\s]+");

    private final AiSupportProperties properties;
    private final ParcelScopeTokenService tokens;
    private final Executor executor;
    private final SentinelConfig sentinel;
    private final ObjectMapper json;
    private final HttpClient client;
    private final URI queryUrl;
    private final Duration timeout;

    AiSupportGateway(AiSupportProperties properties, ParcelScopeTokenService tokens,
                     @Qualifier("crossLanguageExecutor") Executor executor, SentinelConfig sentinel, ObjectMapper json) {
        this.properties = properties;
        this.tokens = tokens;
        this.executor = executor;
        this.sentinel = sentinel;
        this.json = json;
        this.timeout = Duration.ofMillis(properties.timeoutMs());
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
        this.queryUrl = properties.baseUrl().resolve("/api/v1/agent/support/query");
    }

    CompletableFuture<SupportReply> query(long parcelId, String phone, String question, AiSupportFacadeService.Snapshot snapshot) {
        if (!properties.enabled()) {
            return CompletableFuture.completedFuture(fallback(snapshot, "DISABLED"));
        }
        String trace = TraceContext.current();
        String scope = tokens.issue(parcelId, phone, trace);
        var input = new AgentQuery(Long.toString(parcelId), PHONE_OR_LINK.matcher(question).replaceAll("[已隐藏]"), scope, trace);

        final AsyncEntry entry;
        try {
            // The result may arrive on the worker or timeout thread. An async entry can exit on either.
            entry = SphU.asyncEntry(RESOURCE);
        } catch (BlockException blocked) {
            sentinel.recordBlocked(RESOURCE);
            return CompletableFuture.completedFuture(fallback(snapshot, "SENTINEL_BLOCKED"));
        }
        sentinel.recordPassed(RESOURCE);

        CompletableFuture<AgentReply> result = new CompletableFuture<>();
        var task = new FutureTask<Void>(() -> {
            try {
                if (!result.isDone()) {
                    result.complete(send(input));
                }
            } catch (IOException | InterruptedException | RuntimeException failure) {
                result.completeExceptionally(failure);
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
            return null;
        });
        var reply = result.orTimeout(properties.timeoutMs(), MILLISECONDS).handle((answer, failure) -> {
            try {
                return resolve(snapshot, answer, failure, entry);
            } finally {
                entry.exit();
                if (failure instanceof TimeoutException) {
                    task.cancel(true);
                }
            }
        });
        try {
            executor.execute(task);
        } catch (RejectedExecutionException rejected) {
            result.completeExceptionally(rejected);
        }
        return reply;
    }

    private AgentReply send(AgentQuery input) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(queryUrl)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(ParcelScopeTokenService.INTERNAL_HEADER, properties.internalToken())
                .header(ParcelScopeTokenService.SCOPE_HEADER, input.scopeToken())
                .header("X-Trace-Id", input.traceId())
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(input), StandardCharsets.UTF_8))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() >= 500) {
                throw new DownstreamFailure("DOWNSTREAM_5XX");
            }
            if (response.statusCode() != 200) {
                throw new DownstreamFailure("DOWNSTREAM_REJECTED");
            }
            byte[] content = body.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (content.length > MAX_RESPONSE_BYTES) {
                throw new DownstreamFailure("INVALID_REPLY");
            }
            return json.readValue(content, AgentReply.class);
        }
    }

    private SupportReply resolve(AiSupportFacadeService.Snapshot snapshot, AgentReply answer, Throwable failure,
                                 AsyncEntry entry) {
        if (failure != null) {
            String reason = switch (failure) {
                case HttpTimeoutException ignored -> "TIMEOUT";
                case TimeoutException ignored -> "TIMEOUT";
                case RejectedExecutionException ignored -> "EXECUTOR_REJECTED";
                case DownstreamFailure downstream -> downstream.getMessage();
                case IOException ignored -> "DOWNSTREAM_IO";
                case InterruptedException ignored -> "DOWNSTREAM_IO";
                default -> "INVALID_REPLY";
            };
            if (reason.equals("TIMEOUT") || reason.equals("EXECUTOR_REJECTED") || reason.equals("DOWNSTREAM_IO")
                    || reason.equals("DOWNSTREAM_5XX")) {
                Tracer.traceEntry(failure, entry);
            }
            return fallback(snapshot, reason);
        }
        if (answer == null || answer.degraded() == null || answer.answer() == null || answer.answer().isBlank()
                || PHONE_OR_LINK.matcher(answer.answer()).find()) {
            return fallback(snapshot, "INVALID_REPLY");
        }
        if (answer.degraded()) {
            if (Boolean.TRUE.equals(answer.verifiedFallback())) {
                sentinel.recordDegraded(RESOURCE);
                return new SupportReply(answer.answer(), true, "AGENT_DEGRADED", snapshot.facts(), snapshot.manualSupport());
            }
            return fallback(snapshot, "AGENT_DEGRADED");
        }
        return new SupportReply(answer.answer(), false, null, snapshot.facts(), snapshot.manualSupport());
    }

    private SupportReply fallback(AiSupportFacadeService.Snapshot snapshot, String reason) {
        sentinel.recordDegraded(RESOURCE);
        return new SupportReply(snapshot.facts().statusSummary() + "如需进一步核实，请联系人工客服。",
                true, reason, snapshot.facts(), snapshot.manualSupport());
    }

    @PreDestroy
    void stop() {
        client.shutdownNow();
    }

    private record AgentQuery(String parcelId, String question, String scopeToken, String traceId) {}

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record AgentReply(String answer, Boolean degraded, Boolean verifiedFallback) {}

    private static final class DownstreamFailure extends RuntimeException {
        private DownstreamFailure(String reason) {
            super(reason);
        }
    }

    record SupportReply(String answer, boolean degraded, String fallbackReason,
                        AiSupportFacadeService.AiParcelFacts facts,
                        AiSupportFacadeService.ManualSupportInfo manualSupport) {}
}

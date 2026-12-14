package org.example.delivery.fulfillment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import org.example.delivery.eta.TripRoutes.Coordinates;
import org.example.delivery.governance.SentinelConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class AmapDirections {
    private static final String RESOURCE = "eta:amap";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final int CONVERSION_BATCH_SIZE = 40;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build();
    private final ObjectMapper json;
    private final String baseUrl;
    private final String key;
    private final SentinelConfig sentinel;

    AmapDirections(ObjectMapper json,
                   @Value("${delivery.presence.amap.base-url:https://restapi.amap.com}") String baseUrl,
                   @Value("${delivery.presence.amap.key:}") String key,
                   SentinelConfig sentinel) {
        this.json = json;
        this.baseUrl = baseUrl;
        this.key = key;
        this.sentinel = sentinel;
    }

    boolean configured() {
        return !key.isBlank();
    }

    RoadCost route(List<Coordinates> points) {
        return guarded(() -> {
            long deadline = System.nanoTime() + QUERY_TIMEOUT.toNanos();
            var converted = convert(points, deadline);
            long meters = 0;
            long seconds = 0;
            for (int i = 1; i < converted.size(); i++) {
                var result = get("/v5/direction/electrobike", Map.of("origin", converted.get(i - 1),
                        "destination", converted.get(i), "show_fields", "cost"), deadline);
                var path = result.path("route").path("paths").path(0);
                meters = Math.addExact(meters, nonnegative(path.path("distance")));
                seconds = Math.addExact(seconds, nonnegative(path.path("cost").path("duration")));
            }
            return new RoadCost(meters, seconds);
        });
    }

    String address(Coordinates point) {
        return guarded(() -> {
            long deadline = System.nanoTime() + QUERY_TIMEOUT.toNanos();
            var location = convert(List.of(point), deadline).getFirst();
            var result = get("/v3/geocode/regeo", Map.of("location", location, "extensions", "base"), deadline)
                    .path("regeocode");
            var formatted = result.path("formatted_address");
            if (formatted.isTextual() && !formatted.asText().isBlank()) {
                return formatted.asText();
            }
            var components = result.path("addressComponent");
            var street = components.path("streetNumber");
            var address = Stream.of(components.path("province"), components.path("city"), components.path("district"),
                            components.path("township"), street.path("street"), street.path("number"))
                    .filter(JsonNode::isTextual).map(JsonNode::asText).filter(value -> !value.isBlank())
                    .distinct().collect(Collectors.joining());
            return address.isEmpty() ? null : address;
        });
    }

    private <T> T guarded(Supplier<T> call) {
        if (!configured()) {
            return null;
        }
        Entry entry = null;
        try {
            entry = SphU.entry(RESOURCE);
            sentinel.recordPassed(RESOURCE);
            return call.get();
        } catch (DegradeException degraded) {
            sentinel.recordDegraded(RESOURCE);
            return null;
        } catch (BlockException blocked) {
            sentinel.recordBlocked(RESOURCE);
            return null;
        } catch (Unavailable | IllegalArgumentException | ArithmeticException | JacksonException ex) {
            if (entry != null) {
                Tracer.traceEntry(ex, entry);
            }
            sentinel.recordDegraded(RESOURCE);
            return null;
        } finally {
            if (entry != null) {
                entry.exit();
            }
        }
    }

    private List<String> convert(List<Coordinates> points, long deadline) {
        var converted = new ArrayList<String>();
        for (int start = 0; start < points.size(); start += CONVERSION_BATCH_SIZE) {
            var batch = points.subList(start, Math.min(start + CONVERSION_BATCH_SIZE, points.size()));
            var locations = String.join("|", batch.stream().map(AmapDirections::format).toList());
            var result = get("/v3/assistant/coordinate/convert", Map.of("locations", locations, "coordsys", "gps"), deadline);
            var pairs = result.path("locations").asText().split(";", -1);
            if (pairs.length != batch.size()) {
                throw new Unavailable();
            }
            for (String pair : pairs) {
                var components = pair.split(",", -1);
                if (components.length != 2) {
                    throw new Unavailable();
                }
                var point = new Coordinates(Double.parseDouble(components[0]), Double.parseDouble(components[1]));
                if (!point.valid()) {
                    throw new Unavailable();
                }
                converted.add(format(point));
            }
        }
        return converted;
    }

    private JsonNode get(String path, Map<String, String> parameters, long deadline) {
        var uri = UriComponentsBuilder.fromUriString(baseUrl).path(path).queryParam("key", key)
                .queryParam("output", "json");
        parameters.forEach(uri::queryParam);
        long timeout = Math.min(REQUEST_TIMEOUT.toNanos(), deadline - System.nanoTime());
        if (timeout <= 0) {
            throw new Unavailable();
        }
        var request = HttpRequest.newBuilder(URI.create(uri.build().encode().toUriString()))
                .timeout(Duration.ofNanos(timeout)).GET().build();
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            var response = pending.get(timeout, TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200) {
                throw new Unavailable();
            }
            var body = json.readTree(response.body());
            if (body == null || !"1".equals(body.path("status").asText())) {
                throw new Unavailable();
            }
            return body;
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (TimeoutException | ExecutionException ex) {
            pending.cancel(true);
            throw new Unavailable();
        }
    }

    private static String format(Coordinates point) {
        return String.format(Locale.ROOT, "%.6f,%.6f", point.longitude(), point.latitude());
    }

    private static long nonnegative(JsonNode value) {
        long number = Long.parseLong(value.asText());
        if (number < 0) {
            throw new Unavailable();
        }
        return number;
    }

    record RoadCost(long meters, long seconds) {}
    private static final class Unavailable extends RuntimeException {}
}

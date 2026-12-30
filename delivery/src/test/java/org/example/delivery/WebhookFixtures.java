package org.example.delivery;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 电商拦截 webhook 合成夹具，供领取/查件/收件人等测试复用。 */
final class WebhookFixtures {
    private WebhookFixtures() {}

    static String interceptBody(String waybill, String kind) {
        return """
                {"waybillNo":"%s","kind":"%s"}
                """.formatted(waybill, kind);
    }

    static HttpResponse<String> sendIntercept(int port, HttpClient client, String body, String key, boolean valid)
            throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("Test-Webhook-Secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = valid ? HexFormat.of().formatHex(mac.doFinal(((key == null ? "" : key) + "\n" + body)
                .getBytes(StandardCharsets.UTF_8))) : "0".repeat(64);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/integrations/ecommerce/intercepts"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-Webhook-Signature", signature).POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
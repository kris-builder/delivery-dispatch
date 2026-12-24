package org.example.delivery.identity;

import jakarta.servlet.http.HttpServletRequest;
import org.example.delivery.web.ApiProblems;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("demo-showcase & identity-demo & recipient-demo & !prod")
class ShowcaseAccessController {
    private final RecipientDemoInbox inbox;
    private final RecipientLogin login;

    ShowcaseAccessController(RecipientDemoInbox inbox, RecipientLogin login) {
        this.inbox = inbox;
        this.login = login;
    }

    @GetMapping("/api/v1/demo/availability")
    ResponseEntity<Availability> availability() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Availability(true));
    }

    @PostMapping("/api/v1/recipient-auth/demo-inbox")
    ResponseEntity<DemoOtp> read(@RequestBody DeliveryRequest delivery, HttpServletRequest request) {
        var pending = inbox.pending(delivery.challengeId(), request).filter(login::canReadDelivery)
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未找到有效的演示验证码。"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new DemoOtp(pending.code()));
    }

    record Availability(boolean enabled) {}
    record DeliveryRequest(String challengeId) {}
    record DemoOtp(String code) {}

    @GetMapping(value = "/demo-proof/signoff-sample", produces = MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> sampleProof() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body("""
                <!doctype html>
                <html lang="zh-CN">
                <meta charset="utf-8">
                <title>合成签收凭证样例</title>
                <main>
                  <h1>合成签收凭证样例</h1>
                  <p>此页面用于演示凭证的查看方式，无真实签名、照片或收件人资料。</p>
                </main>
                </html>
                """);
    }
}

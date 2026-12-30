package org.example.delivery.identity;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("demo-showcase & identity-demo & !prod")
class ShowcaseAccessController {
    @GetMapping("/api/v1/demo/availability")
    ResponseEntity<Availability> availability() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Availability(true));
    }

    record Availability(boolean enabled) {}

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

package org.example.delivery.identity;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exists only under the recipient-demo profile so the browser can complete the one-click recipient demo login
 * without the Vite dev middleware that reads the simulated inbox.
 */
@RestController
@Profile("recipient-demo")
class RecipientDemoOtpController {
    private final RecipientDemoInbox inbox;

    RecipientDemoOtpController(RecipientDemoInbox inbox) {
        this.inbox = inbox;
    }

    @GetMapping("/api/v1/recipient-auth/demo-otp")
    DemoOtp latest() {
        return new DemoOtp(inbox.latestCode().orElse(null));
    }

    record DemoOtp(String code) {}
}

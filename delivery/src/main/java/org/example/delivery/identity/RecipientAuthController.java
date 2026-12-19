package org.example.delivery.identity;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/recipient-auth")
class RecipientAuthController {
    private final RecipientLogin login;
    private final AuthSessions sessions;
    private final ObjectProvider<RecipientDemoInbox> inbox;
    private final int timeoutSeconds;

    RecipientAuthController(RecipientLogin login, AuthSessions sessions, ObjectProvider<RecipientDemoInbox> inbox,
                            @Value("${delivery.recipient.session-timeout:30m}") Duration timeout) {
        this.login = login;
        this.sessions = sessions;
        this.inbox = inbox;
        this.timeoutSeconds = AuthSessions.timeoutSeconds(timeout);
    }

    @PostMapping("/otp-challenges")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ChallengeAccepted issue(@RequestBody ChallengeRequest request, HttpServletRequest http) {
        RecipientDemoInbox delivery = inbox.getIfAvailable();
        if (delivery == null || !delivery.canDeliver()) {
            throw new ApiProblems.Failure(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "验证码发送暂不可用。");
        }
        login.discardExpired();
        RecipientLogin.Issued issued = login.issue(request.phone(), RecipientDemoInbox.DEMO_PHONES);
        try {
            delivery.deliver(issued, http);
        } catch (ApiProblems.Failure failure) {
            login.discardFailed(issued.id());
            throw failure;
        }
        return new ChallengeAccepted(issued.id(), issued.expiresAt());
    }

    @PostMapping("/login")
    RecipientSession verify(@RequestBody Credentials request, HttpServletRequest http, HttpServletResponse response) {
        RecipientDemoInbox delivery = inbox.getIfAvailable();
        if (delivery != null && !delivery.permitsVerification(request.challengeId(), http)) throw invalidOtp();
        RecipientPrincipal recipient = login.verify(request.phone(), request.challengeId(), request.code())
                .orElseThrow(RecipientAuthController::invalidOtp);
        if (delivery != null) delivery.clear(http);
        var authentication = UsernamePasswordAuthenticationToken.authenticated(recipient, null,
                List.of(new SimpleGrantedAuthority(EmployeeSecurity.RECIPIENT_AUTHORITY)));
        sessions.establish(authentication, timeoutSeconds, http, response);
        return RecipientSession.from(recipient);
    }

    private static ApiProblems.Failure invalidOtp() {
        return new ApiProblems.Failure(HttpStatus.UNAUTHORIZED, "INVALID_OTP", "验证码无效，请核对或重新获取。");
    }

    @GetMapping("/session")
    RecipientSession current(@AuthenticationPrincipal RecipientPrincipal recipient) {
        return RecipientSession.from(recipient);
    }

    record ChallengeRequest(String phone) {}
    record ChallengeAccepted(String challengeId, OffsetDateTime expiresAt) {}
    record Credentials(String phone, String challengeId, String code) {}

    record RecipientSession(String type, String recipientId) {
        static RecipientSession from(RecipientPrincipal principal) {
            return new RecipientSession("RECIPIENT", Long.toString(principal.recipientId()));
        }
    }
}

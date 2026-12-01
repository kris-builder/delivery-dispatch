package org.example.delivery.identity;

import java.time.Duration;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Component;

@Component
class AuthSessions {
    private final HttpSessionSecurityContextRepository contexts;
    private final HttpSessionCsrfTokenRepository csrfTokens;

    AuthSessions(HttpSessionSecurityContextRepository contexts, HttpSessionCsrfTokenRepository csrfTokens) {
        this.contexts = contexts;
        this.csrfTokens = csrfTokens;
    }

    void establish(Authentication authentication, int timeoutSeconds, HttpServletRequest request,
                   HttpServletResponse response) {
        var session = request.getSession();
        request.changeSessionId();
        session.setMaxInactiveInterval(timeoutSeconds);
        csrfTokens.saveToken(null, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
    }

    static int timeoutSeconds(Duration timeout) {
        int seconds = Math.toIntExact(timeout.toSeconds());
        if (seconds < 1) throw new IllegalArgumentException("Session timeout must be at least one second");
        return seconds;
    }
}

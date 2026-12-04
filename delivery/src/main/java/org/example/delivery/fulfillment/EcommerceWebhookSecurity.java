package org.example.delivery.fulfillment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class EcommerceWebhookSecurity {
    static final String PATH = "/api/v1/integrations/ecommerce/intercepts";
    static final String SIGNED_BODY = "ecommerceWebhookSignedBody";
    private static final int MAX_BODY_BYTES = 8192;

    @Bean
    @Order(1)
    SecurityFilterChain ecommerceWebhookChain(HttpSecurity http, ObjectMapper json,
            @Value("${delivery.ecommerce-webhook.secret:}") String secret) throws Exception {
        return http
                .securityMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, PATH))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .addFilterBefore(new SignatureFilter(json, secret), AuthorizationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
    }

    private static final class SignatureFilter extends OncePerRequestFilter {
        private final ObjectMapper json;
        private final String secret;

        private SignatureFilter(ObjectMapper json, String secret) {
            this.json = json;
            this.secret = secret;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            response.setHeader(ApiProblems.REQUEST_ID, UUID.randomUUID().toString());
            var signatures = request.getHeaders("X-Webhook-Signature");
            String signature = signatures.hasMoreElements() ? signatures.nextElement() : "";
            if (secret.isBlank() || !signature.matches("[0-9a-fA-F]{64}") || signatures.hasMoreElements()) {
                reject(response);
                return;
            }

            var keys = request.getHeaders("Idempotency-Key");
            String key = keys.hasMoreElements() ? keys.nextElement() : "";
            if (keys.hasMoreElements()) {
                reject(response);
                return;
            }
            byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                ApiProblems.write(json, response, HttpStatus.PAYLOAD_TOO_LARGE, "INVALID_REQUEST", "回调报文过长。");
                return;
            }
            if (!MessageDigest.isEqual(sign(key, body), HexFormat.of().parseHex(signature))) {
                reject(response);
                return;
            }
            request.setAttribute(SIGNED_BODY, body);
            chain.doFilter(request, response);
        }

        private byte[] sign(String key, byte[] body) {
            try {
                var mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                mac.update((key + "\n").getBytes(StandardCharsets.UTF_8));
                return mac.doFinal(body);
            } catch (GeneralSecurityException failure) {
                throw new IllegalStateException("HmacSHA256 unavailable", failure);
            }
        }

        private void reject(HttpServletResponse response) throws IOException {
            ApiProblems.write(json, response, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "回调签名无效。");
        }
    }
}

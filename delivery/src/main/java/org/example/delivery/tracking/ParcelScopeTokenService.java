package org.example.delivery.tracking;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
class ParcelScopeTokenService {
    static final String INTERNAL_HEADER = "X-Internal-Service-Token";
    static final String SCOPE_HEADER = "X-Parcel-Scope-Token";
    private static final Logger log = LoggerFactory.getLogger(ParcelScopeTokenService.class);
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final AiSupportProperties properties;
    private final SecretKeySpec secret;

    ParcelScopeTokenService(AiSupportProperties properties) {
        this.properties = properties;
        // The checked-in placeholder must never be a signing key.
        boolean placeholderSecret = "local-ai-scope-secret".equals(properties.scopeSecret());
        byte[] key = placeholderSecret ? new SecureRandom().generateSeed(32) : bytes(properties.scopeSecret());
        this.secret = new SecretKeySpec(key, "HmacSHA256");
        if (properties.enabled() && ("local-ai-internal-token".equals(properties.internalToken()) || placeholderSecret)) {
            log.warn("AI support runs with checked-in placeholder credentials; set INTERNAL_SERVICE_TOKEN and "
                    + "AI_SUPPORT_SCOPE_SECRET before exposing this service outside a local demo.");
        }
    }

    String issue(long parcelId, String normalizedPhone, String traceId) {
        long expires = Instant.now().plusSeconds(properties.scopeTtlSeconds()).getEpochSecond();
        String binding = parcelId + "." + traceId + "." + expires;
        // Send a keyed binding, so the normalized phone never leaves Java in the scope token.
        String payload = binding + "." + ENCODER.encodeToString(sign("owner.", binding + "." + normalizedPhone));
        return payload + "." + ENCODER.encodeToString(sign("scope.", payload));
    }

    Optional<Scope> verify(String token, long parcelId) {
        if (token == null || token.length() > 200) {
            return Optional.empty();
        }
        String[] fields = token.split("\\.", -1);
        if (fields.length != 5 || !Long.toString(parcelId).equals(fields[0])
                || !fields[1].matches("[A-Za-z0-9_-]{1,64}")) {
            return Optional.empty();
        }
        try {
            String payload = token.substring(0, token.lastIndexOf('.'));
            byte[] signature = DECODER.decode(fields[4]);
            if (!MessageDigest.isEqual(sign("scope.", payload), signature)
                    || !ENCODER.encodeToString(signature).equals(fields[4])
                    || Long.parseLong(fields[2]) <= Instant.now().getEpochSecond()) {
                return Optional.empty();
            }
            return Optional.of(new Scope(String.join(".", fields[0], fields[1], fields[2]), DECODER.decode(fields[3])));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    boolean matchesOwner(Scope scope, String normalizedPhone) {
        return MessageDigest.isEqual(sign("owner.", scope.binding() + "." + normalizedPhone), scope.ownerTag());
    }

    boolean acceptsInternalToken(String supplied) {
        return supplied != null && MessageDigest.isEqual(bytes(properties.internalToken()), bytes(supplied));
    }

    private byte[] sign(String domain, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            return mac.doFinal(bytes(domain + value));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("HmacSHA256 unavailable", unavailable);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    record Scope(String binding, byte[] ownerTag) {}
}

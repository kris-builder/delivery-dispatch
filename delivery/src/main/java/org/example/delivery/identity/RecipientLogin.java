package org.example.delivery.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class RecipientLogin {
    private static final int MAX_ATTEMPTS = 5;
    private static final String LOCK_CHALLENGE = """
            SELECT recipient_id, challenge_id, code_hash, issued_at, expires_at, attempts, consumed_at
            FROM recipient_login_challenge WHERE phone_key = :key FOR UPDATE
            """;

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final SecureRandom random = new SecureRandom();

    RecipientLogin(JdbcClient jdbc, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    @Transactional
    public Issued issue(String phone, Set<String> supportedPhones) {
        String normalized = normalize(phone);
        if (normalized == null) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请输入有效的中国大陆手机号。");
        }
        String key = phoneKey(normalized);
        Long recipientId = supportedPhones.contains(normalized) ? activeRecipient(normalized).orElse(null) : null;
        String challengeId = UUID.randomUUID().toString();
        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        String hash = passwords.encode(code);
        LocalDateTime now = BeijingTime.now();
        LocalDateTime expiresAt = now.plusMinutes(5);

        // The unique phone key serializes issue and verification even for a first request.
        jdbc.sql("""
                INSERT INTO recipient_login_challenge
                    (phone_key, recipient_id, challenge_id, code_hash, issued_at, expires_at)
                VALUES (:key, :recipient, :challenge, :hash, :now, :expires)
                ON DUPLICATE KEY UPDATE phone_key = recipient_login_challenge.phone_key
                """).param("key", key).param("recipient", recipientId).param("challenge", challengeId)
                .param("hash", hash).param("now", now).param("expires", expiresAt).update();
        Challenge current = lockChallenge(key).orElseThrow();
        if (!current.id().equals(challengeId)) {
            if (now.isBefore(current.issuedAt().plusMinutes(1))) {
                throw new ApiProblems.Failure(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "请间隔至少一分钟再获取验证码。");
            }
            jdbc.sql("""
                    UPDATE recipient_login_challenge SET recipient_id = :recipient, challenge_id = :challenge,
                        code_hash = :hash, issued_at = :now, expires_at = :expires, attempts = 0, consumed_at = NULL
                    WHERE phone_key = :key
                    """).param("key", key).param("recipient", recipientId).param("challenge", challengeId)
                    .param("hash", hash).param("now", now).param("expires", expiresAt).update();
        }
        return new Issued(challengeId, BeijingTime.fromDatabase(expiresAt), recipientId, code);
    }

    @Transactional
    public Optional<RecipientPrincipal> verify(String phone, String challengeId, String code) {
        String normalized = normalize(phone);
        if (normalized == null || challengeId == null || challengeId.length() != 36 || code == null || !code.matches("[0-9]{6}")) {
            return Optional.empty();
        }
        String key = phoneKey(normalized);
        Challenge challenge = lockChallenge(key).orElse(null);
        LocalDateTime now = BeijingTime.now();
        if (challenge == null || !challenge.id().equals(challengeId) || challenge.consumedAt() != null
                || !now.isBefore(challenge.expiresAt()) || challenge.attempts() >= MAX_ATTEMPTS) {
            return Optional.empty();
        }
        if (!passwords.matches(code, challenge.hash()) || challenge.recipientId() == null) {
            jdbc.sql("UPDATE recipient_login_challenge SET attempts = attempts + 1 WHERE phone_key = :key")
                    .param("key", key).update();
            return Optional.empty();
        }
        int verified = jdbc.sql("""
                UPDATE recipient_account SET verified_at = :now
                WHERE id = :id AND normalized_phone = :phone AND status = 'ACTIVE'
                """).param("now", now).param("id", challenge.recipientId()).param("phone", normalized).update();
        if (verified != 1) return Optional.empty();

        jdbc.sql("UPDATE recipient_login_challenge SET consumed_at = :now WHERE phone_key = :key")
                .param("now", now).param("key", key).update();
        return Optional.of(new RecipientPrincipal(challenge.recipientId(), normalized));
    }

    void discardExpired() {
        jdbc.sql("DELETE FROM recipient_login_challenge WHERE expires_at <= :now LIMIT 100")
                .param("now", BeijingTime.now()).update();
    }

    boolean canReadDelivery(Issued issued) {
        return jdbc.sql("""
                SELECT 1 FROM recipient_login_challenge c
                JOIN recipient_account a ON a.id = c.recipient_id AND a.status = 'ACTIVE'
                WHERE c.challenge_id = :id AND c.recipient_id = :recipient AND c.consumed_at IS NULL
                  AND c.expires_at > :now AND c.attempts < :maxAttempts
                """).param("id", issued.id()).param("recipient", issued.recipientId())
                .param("now", BeijingTime.now()).param("maxAttempts", MAX_ATTEMPTS)
                .query(Integer.class).optional().isPresent();
    }

    void discardFailed(String challengeId) {
        jdbc.sql("DELETE FROM recipient_login_challenge WHERE challenge_id = :id AND consumed_at IS NULL")
                .param("id", challengeId).update();
    }

    private Optional<Long> activeRecipient(String phone) {
        return jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone AND status = 'ACTIVE'")
                .param("phone", phone).query(Long.class).optional();
    }

    private Optional<Challenge> lockChallenge(String key) {
        return jdbc.sql(LOCK_CHALLENGE).param("key", key).query((row, index) -> new Challenge(
                row.getObject("recipient_id", Long.class), row.getString("challenge_id"), row.getString("code_hash"),
                row.getObject("issued_at", LocalDateTime.class), row.getObject("expires_at", LocalDateTime.class),
                row.getInt("attempts"), row.getObject("consumed_at", LocalDateTime.class))).optional();
    }

    private static String normalize(String phone) {
        if (phone == null || phone.length() > 32) return null;
        String cleaned = phone.strip().replace(" ", "").replace("-", "");
        if (cleaned.matches("1[0-9]{10}")) return "+86" + cleaned;
        return cleaned.matches("\\+861[0-9]{10}") ? cleaned : null;
    }

    private static String phoneKey(String phone) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(phone.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    record Issued(String id, OffsetDateTime expiresAt, Long recipientId, String code) {}
    private record Challenge(Long recipientId, String id, String hash, LocalDateTime issuedAt,
                             LocalDateTime expiresAt, int attempts, LocalDateTime consumedAt) {}
}

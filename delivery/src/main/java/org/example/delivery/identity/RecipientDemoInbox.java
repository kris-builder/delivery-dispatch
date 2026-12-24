package org.example.delivery.identity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@Profile("recipient-demo & !prod")
class RecipientDemoInbox implements ApplicationRunner {
    private static final String RECIPIENT_A = "+8610000000101";
    private static final String RECIPIENT_B = "+8610000000102";
    static final Set<String> DEMO_PHONES = Set.of(RECIPIENT_A, RECIPIENT_B);
    private static final String PENDING = RecipientDemoInbox.class.getName() + ".pending";
    private final Path directory;
    private final JdbcClient jdbc;
    private final boolean browserDelivery;

    RecipientDemoInbox(JdbcClient jdbc, Environment environment,
                       @Value("${delivery.recipient.demo-inbox:}") String directory) {
        this.jdbc = jdbc;
        this.directory = directory.isBlank() ? null : Path.of(directory);
        this.browserDelivery = environment.matchesProfiles("demo-showcase & identity-demo");
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        if (directory != null) Files.createDirectories(directory);
        jdbc.sql("""
                INSERT INTO recipient_account (normalized_phone) VALUES (:first), (:second)
                ON DUPLICATE KEY UPDATE normalized_phone = recipient_account.normalized_phone
                """).param("first", RECIPIENT_A).param("second", RECIPIENT_B).update();
    }

    boolean canDeliver() {
        return browserDelivery || directory != null;
    }

    void deliver(RecipientLogin.Issued challenge, HttpServletRequest request) {
        clear(request);
        if (challenge.recipientId() == null) return;
        if (directory != null) {
            try {
                Files.writeString(directory.resolve(challenge.recipientId() + ".txt"), challenge.code());
            } catch (IOException unavailable) {
                throw new ApiProblems.Failure(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "模拟发送暂不可用。");
            }
        }
        if (browserDelivery) request.getSession().setAttribute(PENDING, challenge);
    }

    boolean permitsVerification(String challengeId, HttpServletRequest request) {
        return !browserDelivery || pending(challengeId, request).isPresent();
    }

    Optional<RecipientLogin.Issued> pending(String challengeId, HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(PENDING) instanceof RecipientLogin.Issued pending)
                || !pending.id().equals(challengeId)) return Optional.empty();
        return Optional.of(pending);
    }

    void clear(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) session.removeAttribute(PENDING);
    }
}

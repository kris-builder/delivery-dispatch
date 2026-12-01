package org.example.delivery.identity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@Profile("recipient-demo")
class RecipientDemoInbox implements ApplicationRunner {
    private static final String RECIPIENT_A = "+8610000000101";
    private static final String RECIPIENT_B = "+8610000000102";
    static final Set<String> DEMO_PHONES = Set.of(RECIPIENT_A, RECIPIENT_B);
    private final Path directory;
    private final JdbcClient jdbc;

    RecipientDemoInbox(JdbcClient jdbc, @Value("${delivery.recipient.demo-inbox:../.archive/recipient-inbox}") Path directory) {
        this.jdbc = jdbc;
        this.directory = directory;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        Files.createDirectories(directory);
        jdbc.sql("""
                INSERT INTO recipient_account (normalized_phone) VALUES (:first), (:second)
                ON DUPLICATE KEY UPDATE normalized_phone = recipient_account.normalized_phone
                """).param("first", RECIPIENT_A).param("second", RECIPIENT_B).update();
    }

    void deliver(RecipientLogin.Issued challenge) {
        if (challenge.recipientId() == null) return;
        try {
            Files.writeString(directory.resolve(challenge.recipientId() + ".txt"), challenge.code());
        } catch (IOException unavailable) {
            throw new ApiProblems.Failure(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "模拟发送暂不可用。");
        }
    }
}

package org.example.delivery.operation;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Arrays;

import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class OperationReceipts {
    private static final byte[] PENDING_HASH = new byte[32];

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    OperationReceipts(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void completeOperation(long id, Object result, LocalDateTime now) {
        jdbc.sql("UPDATE operation_receipt SET result = :result, committed_at = :now WHERE id = :id")
                .param("result", json.writeValueAsString(result)).param("now", now).param("id", id).update();
    }

    public StoredOperation reserveOperation(long actor, String command, String key, byte[] hash) {
        return reserveOperation(actor, command, key, hash, null);
    }

    public StoredOperation reserveOperation(long actor, String command, String key, byte[] hash,
                                            LocalDateTime clientOccurredAt) {
        return reserveOperation(ActorType.EMPLOYEE, actor, command, key, hash, clientOccurredAt);
    }

    public StoredOperation reserveOperation(ActorType actorType, long actor, String command, String key, byte[] hash) {
        return reserveOperation(actorType, actor, command, key, hash, null);
    }

    private StoredOperation reserveOperation(ActorType actorType, long actor, String command, String key, byte[] hash,
                                             LocalDateTime clientOccurredAt) {
        var operation = lockOperation(actorType, actor, command, key, hash, clientOccurredAt);
        verifyHash(operation, hash);
        return operation;
    }

    // For requests whose canonical hash requires data from a domain row locked after the receipt.
    public StoredOperation reserveOperationForDeferredHash(long actor, String command, String key) {
        return lockOperation(ActorType.EMPLOYEE, actor, command, key, PENDING_HASH, null);
    }

    public void bindOrVerifyHash(StoredOperation operation, byte[] hash) {
        if (operation.result() == null && Arrays.equals(operation.hash(), PENDING_HASH)) {
            jdbc.sql("UPDATE operation_receipt SET request_hash = :hash WHERE id = :id")
                    .param("hash", hash).param("id", operation.id()).update();
        } else {
            verifyHash(operation, hash);
        }
    }

    private StoredOperation lockOperation(ActorType actorType, long actor, String command, String key, byte[] hash,
                                          LocalDateTime clientOccurredAt) {
        jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, client_occurred_at)
                VALUES (:actorType, :actor, :command, :key, :hash, :clientOccurredAt)
                ON DUPLICATE KEY UPDATE id = operation_receipt.id
                """).param("actorType", actorType.name()).param("actor", actor).param("command", command).param("key", key).param("hash", hash)
                .param("clientOccurredAt", clientOccurredAt).update();
        return jdbc.sql("""
                SELECT id, request_hash, result FROM operation_receipt
                WHERE actor_type = :actorType AND actor_id = :actor AND command = :command AND operation_key = :key
                FOR UPDATE
                """).param("actorType", actorType.name()).param("actor", actor).param("command", command).param("key", key)
                .query((row, i) -> new StoredOperation(row.getLong("id"), row.getBytes("request_hash"), row.getString("result")))
                .single();
    }

    private static void verifyHash(StoredOperation operation, byte[] hash) {
        if (!Arrays.equals(hash, operation.hash())) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "此操作标识已用于不同的请求。");
        }
    }

    public static void requireOperationKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._~-]{1,64}")) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请提供有效的操作标识。");
        }
    }

    public static byte[] hash(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    public enum ActorType { EMPLOYEE, WEBHOOK }

    public record StoredOperation(long id, byte[] hash, String result) {}
}

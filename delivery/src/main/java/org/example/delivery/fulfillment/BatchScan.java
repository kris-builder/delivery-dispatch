package org.example.delivery.fulfillment;

import java.time.LocalDateTime;

import org.example.delivery.operation.OperationReceipts;
import tools.jackson.databind.ObjectMapper;

record BatchScan(String key, String action, String subject, LocalDateTime occurredAt, String option) {
    OperationReceipts.StoredOperation reserve(OperationReceipts operations, ObjectMapper json, long accountId) {
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(this));
        return operations.reserveOperation(accountId, "COURIER_BATCH_SCAN", key, hash, occurredAt);
    }
}

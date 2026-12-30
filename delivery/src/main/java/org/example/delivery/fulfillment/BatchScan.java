package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import com.fasterxml.jackson.annotation.JsonInclude;

import org.example.delivery.operation.OperationReceipts;
import tools.jackson.databind.ObjectMapper;

record BatchScan(String key, String action, String subject, LocalDateTime occurredAt, String option,
                 @JsonInclude(JsonInclude.Include.NON_NULL) Long receivedEventId) {
    OperationReceipts.StoredOperation reserve(OperationReceipts operations, ObjectMapper json, long accountId) {
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(this));
        return operations.reserveOperation(accountId, "COURIER_BATCH_SCAN", key, hash, occurredAt);
    }
}

package org.example.delivery.fulfillment;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Storage abstraction for delivery proof binary objects.
 * Local volume implementation is used in single-node/Compose deployments;
 * production can swap to OSS/S3 by replacing this bean without changing domain logic.
 */
public interface ProofStorage {
    enum DeleteOutcome { DELETED, NOT_FOUND, FAILED }

    boolean configured();

    String save(long parcelId, String extension, byte[] content);

    Optional<Path> resolveReadable(long parcelId, String objectKey);

    DeleteOutcome delete(long parcelId, String objectKey);
}

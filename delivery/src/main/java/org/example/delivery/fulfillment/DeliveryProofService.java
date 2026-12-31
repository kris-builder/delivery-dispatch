package org.example.delivery.fulfillment;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

/**
 * Manages real delivery proof uploads (magic-byte verified), ownership-checked downloads,
 * expiration/revocation lifecycle, and physical file purging.
 */
@Service
public class DeliveryProofService {
    private static final String DEFAULT_MEDIA_TYPE = "application/octet-stream";

    private final JdbcClient jdbc;
    private final ProofStorage storage;
    private final CourierPickups pickups;
    private final ReadCache cache;
    private final long maxBytes;
    private final int retentionDays;

    DeliveryProofService(JdbcClient jdbc, ProofStorage storage, CourierPickups pickups, ReadCache cache,
                         @Value("${delivery.proof.max-bytes:5242880}") long maxBytes,
                         @Value("${delivery.proof.retention-days:90}") int retentionDays) {
        if (maxBytes < 1024 || retentionDays < 1) {
            throw new IllegalArgumentException("签收凭证大小上限和保留天数必须为有效正数");
        }
        this.jdbc = jdbc;
        this.storage = storage;
        this.pickups = pickups;
        this.cache = cache;
        this.maxBytes = maxBytes;
        this.retentionDays = retentionDays;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UploadedProof upload(EmployeePrincipal employee, long parcelId, MultipartFile file) {
        if (parcelId <= 0) {
            throw invalidFile("运单标识无效。");
        }
        if (file == null || file.isEmpty()) {
            throw invalidFile("请选择要上传的签收凭证图片。");
        }
        if (file.getSize() > maxBytes) {
            throw tooLarge();
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw invalidFile("无法读取上传的签收凭证文件。");
        }
        if (bytes.length == 0) {
            throw invalidFile("签收凭证文件不能为空。");
        }
        if (bytes.length > maxBytes) {
            throw tooLarge();
        }
        DetectedType detected = detectImageType(bytes);
        if (detected == null) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "UNSUPPORTED_PROOF_TYPE",
                    "仅支持 JPG、PNG 或 WEBP 格式的签收凭证图片。");
        }

        long worker = pickups.requireNetworkCourier(employee);
        // Verify parcel belongs to this courier's active OUT_FOR_DELIVERY custody.
        boolean owned = jdbc.sql("""
                SELECT 1 FROM parcel
                WHERE id = :parcel AND network_id = :unit
                  AND stage = 'OUT_FOR_DELIVERY' AND holder_kind = 'WORKER' AND holder_employee_id = :worker
                """).param("parcel", parcelId).param("unit", employee.unitId()).param("worker", worker)
                .query(Integer.class).optional().isPresent();
        if (!owned) {
            throw notFound();
        }

        String objectKey = storage.save(parcelId, detected.extension(), bytes);
        try {
            LocalDateTime now = BeijingTime.now();
            LocalDateTime expiresAt = now.plusDays(retentionDays);
            String sha256 = sha256Hex(bytes);
            var keyHolder = new GeneratedKeyHolder();
            jdbc.sql("""
                    INSERT INTO delivery_proof (network_id, parcel_id, object_key, content_type, size_bytes,
                        sha256_hex, uploaded_by, uploaded_at, expires_at)
                    VALUES (:network, :parcel, :key, :contentType, :size, :sha256, :uploader, :now, :expires)
                    """).param("network", employee.unitId()).param("parcel", parcelId).param("key", objectKey)
                    .param("contentType", detected.mediaType()).param("size", (long) bytes.length)
                    .param("sha256", sha256).param("uploader", employee.accountId())
                    .param("now", now).param("expires", expiresAt).update(keyHolder, "id");
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            storage.delete(parcelId, objectKey);
                        }
                    }
                });
            }
            return new UploadedProof(Long.toString(keyHolder.getKey().longValue()), Long.toString(parcelId),
                    objectKey, detected.mediaType(), bytes.length, sha256,
                    BeijingTime.fromDatabase(now), BeijingTime.fromDatabase(expiresAt));
        } catch (RuntimeException ex) {
            storage.delete(parcelId, objectKey);
            throw ex;
        }
    }

    /**
     * Validates an optional proof key during courier delivery confirmation.
     * Caller already holds parcel FOR UPDATE; acquiring delivery_proof FOR SHARE preserves parcel -> delivery_proof lock order.
     */
    Long validateAttachable(long networkId, long parcelId, String objectKey) {
        if (objectKey == null) {
            return null;
        }
        var ownMeta = jdbc.sql("""
                SELECT id, network_id, object_key, expires_at, revoked_at FROM delivery_proof
                WHERE parcel_id = :parcel AND object_key = :key
                FOR SHARE
                """).param("parcel", parcelId).param("key", objectKey)
                .query((rs, i) -> new ProofMeta(rs.getLong("id"), rs.getLong("network_id"), rs.getString("object_key"),
                        rs.getObject("expires_at", LocalDateTime.class),
                        rs.getObject("revoked_at", LocalDateTime.class)))
                .optional();
        if (ownMeta.isPresent()) {
            var meta = ownMeta.get();
            if (meta.networkId() != networkId) {
                throw notFound();
            }
            if (meta.revokedAt() != null || !meta.expiresAt().isAfter(BeijingTime.now())) {
                throw new ApiProblems.Failure(HttpStatus.CONFLICT, "PROOF_EXPIRED",
                        "该签收凭证已过期或失效，请重新上传。");
            }
            // Preserve raw input, but link only the exact canonical metadata key.
            return objectKey.equals(meta.objectKey()) ? meta.id() : null;
        }
        boolean belongsToOtherParcel = jdbc.sql("""
                SELECT 1 FROM delivery_proof WHERE object_key = :key AND parcel_id <> :parcel LIMIT 1
                """).param("key", objectKey).param("parcel", parcelId)
                .query(Integer.class).optional().isPresent();
        if (belongsToOtherParcel) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_PROOF_OWNER",
                    "签收凭证与当前运单不匹配，请重新上传。");
        }
        return null;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public boolean isDownloadable(long parcelId, String objectKey) {
        return resolve(parcelId, objectKey).status() == ResolveStatus.AVAILABLE;
    }

    /**
     * Batch check for staff route-estimates:batch to avoid N+1 database queries.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Set<Long> downloadableParcelIds(Map<Long, String> parcelProofKeys) {
        if (parcelProofKeys == null || parcelProofKeys.isEmpty() || !storage.configured()) {
            return Set.of();
        }
        var validEntries = new HashMap<Long, String>();
        parcelProofKeys.forEach((parcelId, key) -> {
            if (parcelId != null && key != null && !key.isBlank()) {
                validEntries.put(parcelId, key);
            }
        });
        if (validEntries.isEmpty()) {
            return Set.of();
        }
        var metadata = new HashMap<String, StoredMeta>();
        jdbc.sql("""
                SELECT d.parcel_id,d.object_key,d.content_type,d.expires_at,d.revoked_at
                FROM delivery_proof d JOIN parcel p ON p.id=d.parcel_id AND p.network_id=d.network_id
                WHERE d.parcel_id IN (:parcels)
                """).param("parcels", validEntries.keySet()).query(rs -> {
            String composite = rs.getLong("parcel_id") + ":" + rs.getString("object_key");
            metadata.put(composite, new StoredMeta(rs.getString("content_type"),
                    rs.getObject("expires_at", LocalDateTime.class),
                    rs.getObject("revoked_at", LocalDateTime.class)));
        });
        LocalDateTime now = BeijingTime.now();
        var result = new HashSet<Long>();
        for (var entry : validEntries.entrySet()) {
            long parcelId = entry.getKey();
            String key = entry.getValue();
            StoredMeta row = metadata.get(parcelId + ":" + key);
            if (row != null) {
                if (row.revokedAt() != null || !row.expiresAt().isAfter(now)) {
                    continue;
                }
            }
            if (storage.resolveReadable(parcelId, key).isPresent()) {
                result.add(parcelId);
            }
        }
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProofDownload downloadForStaff(EmployeePrincipal employee, long parcelId) {
        if (parcelId <= 0) {
            throw notFound();
        }
        Long worker = switch (employee.role()) {
            case "NETWORK_DISPATCHER", "NETWORK_OPERATOR" -> {
                if (employee.unitId() != employee.networkId()) {
                    throw forbidden();
                }
                yield null;
            }
            case "NETWORK_COURIER" -> pickups.requireNetworkCourier(employee);
            default -> throw forbidden();
        };
        boolean authorized = jdbc.sql("""
                SELECT 1 FROM parcel p
                WHERE p.id = :parcel AND p.network_id = :unit
                  AND (:worker IS NULL
                       OR (p.holder_kind = 'WORKER' AND p.holder_employee_id = :worker)
                       OR EXISTS (
                           SELECT 1 FROM delivery_action dr
                           JOIN custody_handover ch ON ch.event_id = dr.event_id
                           WHERE dr.parcel_id = p.id AND dr.row_kind='RESULT' AND ch.from_kind = 'WORKER' AND ch.from_employee_id = :worker
                       ))
                """).param("parcel", parcelId).param("unit", employee.unitId()).param("worker", worker)
                .query(Integer.class).optional().isPresent();
        if (!authorized) {
            throw notFound();
        }
        String proofKey = jdbc.sql("""
                SELECT COALESCE(dr.legacy_proof_ref,pf.object_key) FROM delivery_action dr
                LEFT JOIN delivery_proof pf ON pf.id=dr.proof_id AND pf.parcel_id=dr.parcel_id
                WHERE dr.parcel_id = :parcel AND dr.row_kind='RESULT'
                  AND dr.action_kind IN ('DELIVERED_TO_RECIPIENT', 'STATION_PICKED_UP')
                  AND NOT EXISTS (SELECT 1 FROM delivery_action newer WHERE newer.row_kind='RESULT' AND newer.supersedes_action_id = dr.id)
                ORDER BY dr.occurred_at DESC, dr.id DESC LIMIT 1
                """).param("parcel", parcelId).query(String.class).optional().orElse(null);
        if (proofKey == null || proofKey.startsWith("/") || proofKey.startsWith("http://") || proofKey.startsWith("https://")) {
            throw notFound();
        }
        ProofDownload download = resolve(parcelId, proofKey);
        return switch (download.status()) {
            case AVAILABLE -> download;
            case EXPIRED -> throw new ApiProblems.Failure(HttpStatus.GONE, "PROOF_EXPIRED", "签收凭证已过期失效。");
            case REVOKED -> throw new ApiProblems.Failure(HttpStatus.GONE, "PROOF_REVOKED", "签收凭证已被网点作废。");
            case MISSING -> throw notFound();
        };
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RevokeResult revoke(EmployeePrincipal employee, long parcelId) {
        InboundBatches.requireNetworkStaff(employee, true);
        if (parcelId <= 0) {
            throw notFound();
        }
        // Lock parcel FOR SHARE first to match parcel -> delivery_proof lock order with CourierDelivery.
        boolean owned = jdbc.sql("SELECT 1 FROM parcel WHERE id = :parcel AND network_id = :network FOR SHARE")
                .param("parcel", parcelId).param("network", employee.unitId())
                .query(Integer.class).optional().isPresent();
        if (!owned) {
            throw notFound();
        }
        var rows = jdbc.sql("""
                SELECT id, object_key FROM delivery_proof
                WHERE network_id = :network AND parcel_id = :parcel AND revoked_at IS NULL
                FOR UPDATE
                """).param("network", employee.unitId()).param("parcel", parcelId)
                .query((rs, i) -> new ProofRef(rs.getLong("id"), parcelId, rs.getString("object_key")))
                .list();
        LocalDateTime now = BeijingTime.now();
        int updated = jdbc.sql("""
                UPDATE delivery_proof SET revoked_at = :now
                WHERE network_id = :network AND parcel_id = :parcel AND revoked_at IS NULL
                """).param("now", now).param("network", employee.unitId()).param("parcel", parcelId).update();
        if (updated > 0) {
            cache.invalidateAfterCommit("parcel:" + parcelId);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        var purgedIds = new ArrayList<Long>();
                        for (var row : rows) {
                            var outcome = storage.delete(parcelId, row.objectKey());
                            if (outcome != ProofStorage.DeleteOutcome.FAILED) {
                                purgedIds.add(row.id());
                            }
                        }
                        markPurged(purgedIds, BeijingTime.now());
                    }
                });
            }
        }
        return new RevokeResult(Long.toString(parcelId), updated);
    }

    public PurgeResult purgeExpired(EmployeePrincipal employee) {
        InboundBatches.requireNetworkStaff(employee, true);
        return purgeExpiredForNetwork(employee.unitId(), BeijingTime.now());
    }

    public PurgeResult purgeExpiredForNetwork(long networkId, LocalDateTime now) {
        // Query only unpurged rows so repeated runs never starve behind already-purged history.
        var rows = jdbc.sql("""
                SELECT id, parcel_id, object_key FROM delivery_proof
                WHERE network_id = :network AND purged_at IS NULL
                  AND (revoked_at IS NOT NULL OR expires_at <= :now)
                ORDER BY id LIMIT 500
                """).param("network", networkId).param("now", now)
                .query((rs, i) -> new ProofRef(rs.getLong("id"), rs.getLong("parcel_id"), rs.getString("object_key")))
                .list();
        int deleted = 0;
        var purgedIds = new ArrayList<Long>();
        for (var ref : rows) {
            var outcome = storage.delete(ref.parcelId(), ref.objectKey());
            if (outcome == ProofStorage.DeleteOutcome.DELETED) {
                deleted++;
                purgedIds.add(ref.id());
            } else if (outcome == ProofStorage.DeleteOutcome.NOT_FOUND) {
                purgedIds.add(ref.id());
            }
        }
        markPurged(purgedIds, now);
        return new PurgeResult(rows.size(), deleted);
    }

    private void markPurged(List<Long> ids, LocalDateTime purgedAt) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.sql("UPDATE delivery_proof SET purged_at = :now WHERE id IN (:ids) AND purged_at IS NULL")
                .param("now", purgedAt).param("ids", ids).update();
    }

    private ProofDownload resolve(long parcelId, String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return ProofDownload.missing();
        }
        var meta = jdbc.sql("""
                SELECT d.content_type,d.expires_at,d.revoked_at
                FROM delivery_proof d JOIN parcel p ON p.id=d.parcel_id AND p.network_id=d.network_id
                WHERE d.parcel_id=:parcel AND BINARY d.object_key=BINARY :key
                """).param("parcel", parcelId).param("key", objectKey)
                .query((rs, i) -> new StoredMeta(rs.getString("content_type"),
                        rs.getObject("expires_at", LocalDateTime.class),
                        rs.getObject("revoked_at", LocalDateTime.class)))
                .optional();
        if (meta.isPresent()) {
            var row = meta.get();
            if (row.revokedAt() != null) {
                return ProofDownload.revoked();
            }
            if (!row.expiresAt().isAfter(BeijingTime.now())) {
                return ProofDownload.expired();
            }
            Optional<Path> file = storage.resolveReadable(parcelId, objectKey);
            if (file.isEmpty()) {
                return ProofDownload.missing();
            }
            return ProofDownload.available(file.get(), row.contentType(), extensionFor(row.contentType()));
        }
        // Legacy fallback: read-only proof mounted directly in proofRoot/{parcelId}/{objectKey}.
        Optional<Path> legacy = storage.resolveReadable(parcelId, objectKey);
        return legacy.map(path -> ProofDownload.available(path, DEFAULT_MEDIA_TYPE, null))
                .orElseGet(ProofDownload::missing);
    }

    static DetectedType detectImageType(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return new DetectedType("image/jpeg", "jpg");
        }
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89
                && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return new DetectedType("image/png", "png");
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return new DetectedType("image/webp", "webp");
        }
        return null;
    }

    private static String extensionFor(String mediaType) {
        return switch (mediaType) {
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            default -> null;
        };
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private ApiProblems.Failure tooLarge() {
        String limitText = maxBytes >= 1024 * 1024
                ? (maxBytes / (1024 * 1024)) + "MB"
                : (maxBytes / 1024) + "KB";
        return new ApiProblems.Failure(HttpStatus.PAYLOAD_TOO_LARGE, "PROOF_TOO_LARGE",
                "签收凭证图片超过大小上限（最大 " + limitText + "）。");
    }

    private static ApiProblems.Failure invalidFile(String message) {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_PROOF_FILE", message);
    }

    private static ApiProblems.Failure notFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可操作的包裹或凭证。");
    }

    private static ApiProblems.Failure forbidden() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前岗位无权访问签收凭证。");
    }

    record DetectedType(String mediaType, String extension) {}
    private record ProofMeta(long id, long networkId, String objectKey, LocalDateTime expiresAt, LocalDateTime revokedAt) {}
    private record StoredMeta(String contentType, LocalDateTime expiresAt, LocalDateTime revokedAt) {}
    private record ProofRef(long id, long parcelId, String objectKey) {}

    public enum ResolveStatus { AVAILABLE, EXPIRED, REVOKED, MISSING }

    public record ProofDownload(ResolveStatus status, Path file, String mediaType, String extension) {
        static ProofDownload available(Path file, String mediaType, String extension) {
            return new ProofDownload(ResolveStatus.AVAILABLE, file, mediaType, extension);
        }
        static ProofDownload expired() { return new ProofDownload(ResolveStatus.EXPIRED, null, null, null); }
        static ProofDownload revoked() { return new ProofDownload(ResolveStatus.REVOKED, null, null, null); }
        static ProofDownload missing() { return new ProofDownload(ResolveStatus.MISSING, null, null, null); }
    }

    public record UploadedProof(String id, String parcelId, String objectKey, String contentType, long sizeBytes,
                                String sha256, OffsetDateTime uploadedAt, OffsetDateTime expiresAt) {}
    public record RevokeResult(String parcelId, int revokedCount) {}
    public record PurgeResult(int checkedCount, int deletedFilesCount) {}
}

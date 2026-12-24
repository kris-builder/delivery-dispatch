package org.example.delivery.fulfillment;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class LocalProofStorage implements ProofStorage {
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("jpg", "png", "webp");

    private final Path proofRoot;

    LocalProofStorage(@Value("${delivery.proof-root:}") String root) {
        this.proofRoot = root == null || root.isBlank() ? null : Path.of(root.strip());
    }

    @Override
    public boolean configured() {
        return proofRoot != null;
    }

    @Override
    public String save(long parcelId, String extension, byte[] content) {
        if (!configured()) {
            throw new ApiProblems.Failure(HttpStatus.SERVICE_UNAVAILABLE, "PROOF_STORAGE_UNAVAILABLE",
                    "签收凭证存储目录尚未配置，请联系管理员。");
        }
        if (parcelId <= 0 || extension == null || !ALLOWED_EXTENSIONS.contains(extension)) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_PROOF_FILE", "凭证文件参数无效。");
        }
        try {
            Files.createDirectories(proofRoot);
            Path root = proofRoot.toRealPath();
            Path folder = root.resolve(Long.toString(parcelId)).normalize();
            if (!folder.startsWith(root)) {
                throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_PROOF_FILE", "凭证路径无效。");
            }
            Files.createDirectories(folder);
            Path realFolder = folder.toRealPath();
            if (!realFolder.startsWith(root)) {
                throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_PROOF_FILE", "凭证存储目录越界。");
            }
            String objectKey = UUID.randomUUID().toString().replace("-", "") + "." + extension;
            Path target = realFolder.resolve(objectKey).normalize();
            Path temp = Files.createTempFile(realFolder, ".proof-", ".tmp");
            try {
                Files.write(temp, content);
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException fallback) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException ex) {
                Files.deleteIfExists(temp);
                throw ex;
            }
            return objectKey;
        } catch (IOException ex) {
            throw new ApiProblems.Failure(HttpStatus.INTERNAL_SERVER_ERROR, "PROOF_STORAGE_ERROR",
                    "保存签收凭证失败，请稍后重试。");
        }
    }

    @Override
    public Optional<Path> resolveReadable(long parcelId, String objectKey) {
        if (!configured() || parcelId <= 0 || !isSafeRelativeKey(objectKey)) {
            return Optional.empty();
        }
        try {
            Path root = proofRoot.toRealPath();
            Path folder = root.resolve(Long.toString(parcelId)).normalize();
            if (!folder.startsWith(root) || !Files.isDirectory(folder)) {
                return Optional.empty();
            }
            Path realFolder = folder.toRealPath();
            if (!realFolder.startsWith(root)) {
                return Optional.empty();
            }
            Path file = realFolder.resolve(objectKey).toRealPath();
            return file.startsWith(realFolder) && Files.isRegularFile(file) && Files.isReadable(file)
                    ? Optional.of(file) : Optional.empty();
        } catch (IOException unavailable) {
            return Optional.empty();
        }
    }

    @Override
    public DeleteOutcome delete(long parcelId, String objectKey) {
        if (!configured() || parcelId <= 0 || !isSafeRelativeKey(objectKey)) {
            return DeleteOutcome.NOT_FOUND;
        }
        try {
            if (!Files.exists(proofRoot)) {
                return DeleteOutcome.NOT_FOUND;
            }
            Path root = proofRoot.toRealPath();
            Path folder = root.resolve(Long.toString(parcelId)).normalize();
            if (!folder.startsWith(root) || !Files.isDirectory(folder)) {
                return DeleteOutcome.NOT_FOUND;
            }
            Path realFolder = folder.toRealPath();
            if (!realFolder.startsWith(root)) {
                return DeleteOutcome.FAILED;
            }
            Path target = realFolder.resolve(objectKey).normalize();
            if (!target.startsWith(realFolder)) {
                return DeleteOutcome.FAILED;
            }
            if (!Files.exists(target)) {
                return DeleteOutcome.NOT_FOUND;
            }
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realFolder) || !Files.isRegularFile(realTarget)) {
                return DeleteOutcome.FAILED;
            }
            return Files.deleteIfExists(realTarget) ? DeleteOutcome.DELETED : DeleteOutcome.NOT_FOUND;
        } catch (IOException ex) {
            return DeleteOutcome.FAILED;
        }
    }

    static boolean isSafeRelativeKey(String key) {
        if (key == null || key.isBlank() || key.length() > 255) {
            return false;
        }
        if (!key.matches("[A-Za-z0-9._/\\-]+")) {
            return false;
        }
        return Arrays.stream(key.split("/", -1))
                .noneMatch(part -> part.isEmpty() || ".".equals(part) || "..".equals(part));
    }
}

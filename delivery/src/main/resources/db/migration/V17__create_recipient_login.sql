CREATE TABLE recipient_account (
    id BIGINT NOT NULL AUTO_INCREMENT,
    normalized_phone VARCHAR(20) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    verified_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_recipient_phone UNIQUE (normalized_phone),
    CONSTRAINT ck_recipient_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recipient_login_challenge (
    phone_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recipient_id BIGINT NULL,
    challenge_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    code_hash VARCHAR(100) NOT NULL,
    issued_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    consumed_at DATETIME(6) NULL,
    PRIMARY KEY (phone_key),
    CONSTRAINT uq_recipient_challenge_id UNIQUE (challenge_id),
    KEY ix_recipient_challenge_expiry (expires_at),
    CONSTRAINT fk_recipient_challenge_account FOREIGN KEY (recipient_id) REFERENCES recipient_account (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

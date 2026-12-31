-- Empty-table-only cleanup. Stop every writer from earlier releases before migrating.
-- If any table contains a row, a CHECK fails before touching persistent schema.
-- Only existence flags are read: do not select or log recipient/OTP payloads.
CREATE TEMPORARY TABLE v43_empty_retired_tables_guard (
    has_grid_rules BOOLEAN NOT NULL,
    has_recipient_accounts BOOLEAN NOT NULL,
    has_login_challenges BOOLEAN NOT NULL,
    CONSTRAINT ck_v43_area_grid_rule_empty CHECK (has_grid_rules = FALSE),
    CONSTRAINT ck_v43_recipient_account_empty CHECK (has_recipient_accounts = FALSE),
    CONSTRAINT ck_v43_recipient_login_challenge_empty CHECK (has_login_challenges = FALSE)
) ENGINE=InnoDB;

INSERT INTO v43_empty_retired_tables_guard (has_grid_rules, has_recipient_accounts, has_login_challenges)
SELECT EXISTS (SELECT 1 FROM area_grid_rule),
       EXISTS (SELECT 1 FROM recipient_account),
       EXISTS (SELECT 1 FROM recipient_login_challenge);

DROP TEMPORARY TABLE v43_empty_retired_tables_guard;

-- Single atomic InnoDB DDL. Drop the challenge child before its account parent.
DROP TABLE recipient_login_challenge, recipient_account, area_grid_rule;

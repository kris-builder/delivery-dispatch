-- Only the synthetic identities needed by the pre-V46 migration tests.
INSERT INTO employee_account (unit_id, login_name, password_hash, role_code)
SELECT id, 'dispatcher-zhou', 'unused-migration-fixture', 'NETWORK_DISPATCHER'
FROM org_unit WHERE code = 'JIANGAN-DEMO'
UNION ALL
SELECT id, 'operator-xu', 'unused-migration-fixture', 'NETWORK_OPERATOR'
FROM org_unit WHERE code = 'JIANGAN-DEMO';

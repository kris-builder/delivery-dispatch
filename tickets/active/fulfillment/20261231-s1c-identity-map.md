# S1C-1 — additive identity mapping (V48, not independently deployable)

Status: implementation candidate; independent remote MySQL 8.4 verification pending. Source: 9f23ed4 (33-table candidate/design baseline). No production/personal database has been read or changed.

## Mapping and safety

- V48 only creates and fills employee. No existing FK, worker/account table, runtime SQL, API, credentials, session or historical event/operation payload is changed. Old tables remain authoritative until S1C-2. Do not run an old runtime that continues to write identity data against this intermediate mapping; stop writers during final cutover. Revalidate/backfill identity at cutover if V48 ever ran in isolation. V48 alone temporarily adds one table, is not a count reduction and must not be deployed independently.
- Existing accounts keep account ID as employee.id. Binding is solely explicit worker_id, never numeric coincidence. Profiles without accounts get a deterministic row-number assignment ordered by legacy worker ID, strictly above the maximum of both ID domains. Preserve unique legacy account and profile aliases. Reserve auto-increment above both domains and allocated IDs. Overflow fails before DDL.
- Preserve old login/status, hash, role, unit and session settings verbatim; profile activity and kind are independent. Account-only profile fields are NULL (employment status unknown); profile-only login status NO_LOGIN with NULL credentials/session settings, not a invented account. Legacy NETWORK_TRANSFER_DRIVER account ↔ TRANSFER_DRIVER profile relationship is permitted; retired roles remain historical, even where old status is ACTIVE. Subsequent runtime must keep the existing current-role allowlist; V48 creates no login route.
- Preflight before DDL: invalid ID/status/kind, missing or non-root network, incompatible organization type, explicit role/unit/profile mismatch and ambiguity. No secret or record values in errors. Composite unique network/id plus unit and network foreign keys; because org_unit does not store a same-domain composite parent key, stop writers and validate the organization/root relationship in migration, and maintain the cross-row invariant in subsequent services.
- MySQL DDL auto-commits. After additive insert, verify counts and old values through named bindings, not only counts. Any verification failure leaves both originals unchanged; no blind repair, preserve backup and investigate the orphan candidate before explicit retry.

## Follow-up S1C-2 (not implemented)

Final structured identity FKs must target employee.id (27 external references at V45; S1A moves area_duty.worker_id to delivery_area.fixed_worker_id, S1B may change station scope). Preserve the v1 account and worker namespaces through explicit aliases and retain v1 operation keys, request hash, result JSON, parcel_event.details and old worker alias in v1 wire payloads; avoid guessing IDs by equality. Keep WEBHOOK actor IDs independent. Add shadow/refill worker references with mapping, reconcile custody and fees, then switch runtime and constraints in the same reviewed batch. No retiring old tables before exact history/FK/ACL validation and rollback/restore plan. Current 2 tables + additive candidate remain 3, not the final one-table design.

## Evidence

- New EmployeeIdentityMappingGuardTests (3): preflight abort, overflow guard, ordered additive writes + high-water allocation; offline all passed.
- Added EmployeeIdentityMappingMigrationTests: empty V48; colliding account/profile IDs with explicit binding, no-account/disabled/legacy driver/legacy station role and distinct networks, preservation/uniqueness, whole-domain auto-increment reservation, fail-closed cross-network/role/organization mismatch. Compiled, **not run against MySQL**.
- Offline JDK 21 + Maven 3.10.1 `-o -B -ntp -Dtest=EmployeeIdentityMappingGuardTests,RetiredColumnsGuardTests,AreaFixedOwnerContractTests,StationScopeContractTests test`: 10 passed, 104 main/69 test sources compiled. No Docker/database startup. Full V46/V47/V48 integrated MySQL migration tests and runtime cutover validation remain remote CI gates.

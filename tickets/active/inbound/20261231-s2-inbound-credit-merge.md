# S2 — Consolidate physical inbound receipts and sorting credit (30 → 29)

Base: S1C V49; migration V50. No application schema history before V50 is edited.

## Boundary and invariant

One physical receipt has at most one effective sorting credit. The scanner, the first successful manual area assignee, and the original operator who reported an isolated parcel are not interchangeable. An uncredited receipt keeps all credit fields NULL. When a receipt with a credit is voided, the original beneficiary, source event and original Beijing credited time remain, and both void references point to the same INBOUND_VOIDED event. Rescanning creates a new receipt. No settlement-ledger amount, operation receipt, parcel event, or evidence JSON is rewritten.

## Migration

- Stop writers, verify a restorable backup, then run V50. Explicitly nontransactional V50 first rejects absent source tables/FK or any partially introduced target column, index or constraint. Its data preflight rejects mismatching expected/batch/parcel network, wrong scan or void event, orphan historical references, foreign credited employee, unsupported source event, mismatched credit void, and unverified different-beneficiary isolation release.
- Expand the expected and receipt records, copying the actual old batch network and the four existing credit values. Verify every mapped row and absence of orphan credits before adding constraints and removing the old table.
- Preserve receipt IDs and unique active parcel/scan-event references. Add compound network/batch/parcel, employee, area and same-parcel event FKs and explicit null-safe receipt/credit checks. These constraints do not infer history from current parcel stage or area.
- Retire sort_credit only after verification and constraints. MySQL DDL commits individually; on partial failure restore the verified backup rather than blindly repairing and resuming. Do not manufacture missing evidence or remap credit to the scanner.

## Implementation and verification boundaries

Runtime updates the receipt credit once while holding the existing parcel lock, uses one atomic receipt/credit void statement, retains original operation replay, same-day half-open Beijing interval, and previous v1 response fields. All production sort_credit references are removed except a read-model alias; historical migrations and historical fixtures remain.

Migration regression fixtures cover fresh 29-business-table schema, V49→50 synthetic automatic/manual/release credit and disabled historic beneficiary, credited void and rescan, uncredited receipt and uncredited void, byte-preserving event/result and hash, and fail-closed corrupt history. Five partial-schema fixtures exercise an interrupted initial index, expected or receipt expansion, scanner FK removal, and source table removal without executing further DDL. Existing inbound HTTP tests retain competing scans/manual assignment, overnight boundary, release attribution, rejected cross-network access, failed partial commit and replay scenarios. Updated browser SQL fixtures check the merged table.

Verification at author handoff: static source review, git diff --check, Node syntax checks for both changed E2E scripts passed. Java compilation and true MySQL migration/HTTP execution are pending root-coordinated isolated verification; no local DB, Docker, user records, remote push, or main checkout touched.

## Verification (2026-12-31)

Isolated MySQL 8.4: 55/55 passed (V50 migration 13, InboundBatch 10, InboundReceipt 24, InboundMigration 1, CourierCoreLoop 6, DispatchOverview 1). One test database container and its cleanup helper were used then stopped; pre-existing Docker services were left intact. Fresh schema: 29 active tables. No production migration, remote push or full CI performed.
Additional offline verification: 44/44 backend tests, 66/66 frontend tests, TypeScript/Vite build, document TOC and git diff checks passed.

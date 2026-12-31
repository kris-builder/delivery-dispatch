# S5 V54 and final 23-table acceptance

## Business boundary and migration

On V53 source, retire `inbound_quarantine`, `inbound_quarantine_review`, `parcel_exception`, `exception_action`, `transfer_check` only after explicit historical and typed ownership/operation guards, lossless per-source mapping and checks. `issue_case` preserves raw reporter/observed/expected parcel and per-source legacy aliases. `issue_action` preserves actual verified parcel/receipt, real failed/return/settlement facts, original operations and action IDs. For WRONG A vs B, B's real received event is linked to B, not the reported A; missing never creates invented custody. Old reports, actions and original idempotency hash/results are not rewritten. Same set of staff APIs, no independent consumer, station-business or new feature scope.

## Verification (2026-12-31)

- V54 isolated MySQL 8.4 fresh, historical upgrade, corrupt-source and partial-state guard: 10/10. Fresh count exactly 23 active tables (excludes Flyway schema history and optional V45 archive). Docs enumerate the same approved 23 names.
- Targeted actual HTTP/DB and outbox suite: 66/66 (including issue, inbound, courier lifecycle, real WRONG returns, station pickup, trace, historical migrations, and outbox dedup); reran TransferReceiving with final audit changes and FaultRecovery 5 tests. Final distinct DB+HTTP total 81/81.
- Additional backend non-container 44/44, frontend 66/66, Vue TypeScript/Vite build, browser test script syntax and docs TOC check passed. Full remote CI/Compose/browser end-to-end was not run; this is not a real customer deployment.
- Final consistency audit fixes known old IN_TRANSFER WEB/DB mismatch and missing active transfer-item false-negative, checks active task and READY-code projection against their typed snapshots, and rejects cross-ticket pickup event pointers without extra tables or schema changes.
- All ephemeral Testcontainers sessions were closed after use. Existing GitHub MCP service remained running. Local original main and user database untouched. All batches have independent cherry-pick provenance and documented recovery instructions; no remote push.

## Table counts

33 (V45 clean-model baseline) → 32 (V46 fixed owner) → 31 (V47 station/point) → 30 (V49 staff identity) → 29 (V50 receipt/credit) → 28 (V51 task) → 27 (V52 action) → 26 (V53 authority) → 23 (V54 issues).

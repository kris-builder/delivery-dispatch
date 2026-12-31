# S4: V53 transfer authorization consolidation

Verified source 6b13c44 plus f283147 (demo query), e498c3a (static V51 CHECK predicate instead of catalog-escaped SQL), d67c2f9 (test-only historical activity distinction). V53 retires parcel_authorization after guarded history copy and only the exact transfer_item holds effective station authority. Ready/pickup typed pointers, active code uniqueness, verified physical custody and historical driver facts are kept. Unknown legacy custody never becomes a new permission without actual evidence.

## Executed verification (2026-12-31)

55 distinct real MySQL 8.4 tests passed: 9 V53 migration and 46 targeted HTTP/integration cases (including concurrent redemption, failed return and inbound). First attempt isolated migration failed on MySQL metadata quoting; stopped and discarded the isolated database and corrected the static expression without relaxing V51. On successful rerun, one HTTP fixture assertion incorrectly expected 2 instead of 3 real historical delivered activities; corrected to verify the exact historical A/B/STALE set (3) and current delivered A/B only (2), all 5 cases passed. Each test session was closed; pre-existing GitHub MCP unaffected. No production migration, remote push or full CI.

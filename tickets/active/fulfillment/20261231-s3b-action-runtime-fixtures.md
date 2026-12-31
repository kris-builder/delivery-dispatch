# S3B V52 action runtime fixtures and regression assertions

Base: 1210649. Integration requires V52 plus all runtime cutover branches.
Updated current database fixture queries, browser SQLite-free MySQL E2E fixtures
and showcase seed SQL to select explicit RESULT/ATTEMPT rows. Historical
migration fixtures intentionally retain their original target-schema SQL.

Coverage checks countable failed attempts, replay using the exact pickup cycle
and task revision, synthetic task semantics, terminal result and fee join,
station receipt linkage on READY/PICKED_UP and persisted code expiry, and raw
proof reference with or without metadata linkage. Synthetic legacy READY facts
remain tagged DELIVERY_RESULT with a unique legacy ID.

Verified Git whitespace check, both JavaScript syntax checks and PowerShell
parser; full Java build and MySQL regression must run on integrated revision.
No local DB or Docker run, no network/push.

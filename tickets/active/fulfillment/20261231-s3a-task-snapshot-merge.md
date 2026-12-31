# S3A 当前投递任务收缩与不可变版次快照 / V51

**状态** `dev-complete`（待协调者 Java 编译、真实 MySQL 和业务验收）

**前置 / Worktree** `dfdb3131f2e341cadeafae6b2fd671b5155dd660`；`scope-20261231/s3a-task` 独立分片（V50已在协调者侧验收）。

## 合同与边界

- 现行任务字段归属 parcel，活动指针按旧 `superseded_at IS NULL`，不选最大版本，不补造从未有任务或只有废止历史的运单。实际地址/片区/指派/保管/已领及原版本与时间保持独立。
- 每个历史 agreement 映射一条 `TASK_SNAPSHOT_MIGRATED`，原 ID 由 `legacy_source='DELIVERY_AGREEMENT',legacy_pk` 保全，原确认时间作为发生时间、原确认者只填独立 typed 事实；无操作回执、无 actor、无假同意；迁移时间单独保存，原地址/站点/来源/版本/consent/废止时间逐项核对。
- 真实实收新任务 `TASK_RECORDED` 使用当次 receipt、scan event、真实 operation receipt 与员工，同一事务；未完成、重扫、未知地址、地址冲突、已经有任务历史不得凭空生成。demo `TASK_SNAPSHOT_SYNTHETIC` 按真实导入员工/批次标记，不伪造操作回执或收件人同意。
- task_network_id 只给任务快照，与运单和站点/片区/员工复合FK。active_task_event_id 和 delivery_attempt.task_event_id / task_revision 同票同版次复合FK防普通event作为任务引用；旧失败对应当时旧版，不指向当前快照。旧 API agreement.id 为数字字符串：旧 legacy_pk 原样；新事件 ID 从大于两个旧 ID 域的高水位分配。
- 旧真实 parcel_event ID、JSON、操作回执、金额、消息/去重、实际签收与保管不更新。任务快照不进入物流 latest/timeline，不产生 outbox/派费。合同站点默认仍独立于任务的 HOME/PICKUP。
- 所有旧源验证、同票/跨网点守卫、无损双向核对通过后才退出旧 agreement FK/列及表。V51保留 delivery_attempt 与 delivery_result，S3B另行合并。

## 验收记录

- Source Commit：`f58767e8f1ba3f339bd8cf1cd3a9a01ef929414d`
- Changed Files：V51 Java迁移、ManifestHomeTasks及10处现行读/领/失败/调度SQL、TaskFixtures、V51DeliveryTaskMigrationTests、14类当前HTTP测试夹具/断言、seed-showcase-demo.ps1、pickup-station.e2e.mjs。
- Test Results（本分片静态）：`git diff --check`、`node --check web/tests/pickup-station.e2e.mjs`、PowerShell AST parser 均通过；未运行编译/测试或数据库（协调者集中执行，避免额外本机容器和内存压力）。
- 真库待验收：V51DeliveryTaskMigrationTests（29→28、历史全版次/活动缺失/HOME/PICKUP/在途/冲突、ID碰撞、尝试同票同版、历史JSON及金额副作用、5种异常guard），真HTTP CourierCoreLoopTests、ShowcaseAccessTests、InboundReceiptTests、TransferReceivingHttpTests、TransferBatchHttpTests、CoreConcurrencyHttpTests、Wave1CrossTrackIntegrationTests，以及当前全套回归。
- 原迁移测试固定既有 target，不通过降低目标避免当前回归；旧 fixture 保持历史版本。脚本仅语法核验，未直接运行。

## 恢复 / 风险

MySQL DDL 自动提交，必须停写、停 relay，先验证 pre-V51 备份可恢复；部分失败不能使用 Flyway repair 后盲重试，恢复原备份，对照旧表/事件/回执/金额，排查后重新执行。此工作未使用任何真实数据库或数据，未推送、未合 main，未改变 V1–50。

## Executed verification (2026-12-31)

Real isolated MySQL 8.4: 67 distinct tests passed, including 7 V51 fresh/legacy/guard tests and 60 additional HTTP/integration tests. Initial CourierCoreLoop assertion used TASK_RECORDED for an explicitly synthetic preloaded task; test-only fix 5a63e96 corrected source expectations and all 6 cases passed on rerun. CoreConcurrency used one temporary Redis alongside MySQL; it stopped during its own test lifecycle, and only this test session's containers were stopped. No user database migration, remote push or full CI performed.

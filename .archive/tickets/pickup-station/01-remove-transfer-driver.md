# 移除转运司机角色 · 网点直送驿站单交接（收尾）

Status: dev-complete（待独立审查与合入）

## 目标

落地 ADR-050：移除转运司机岗位，网点直送下属驿站。实物在途归网点（`NETWORK`），驿站站长实收才转驿站；破损/错件由网点操作员本人扫码一次确认收回，无司机携带中间态。补齐 `59d5f7f`（生产代码+V38）遗留的测试适配、V38 在途升级缺口、E2E 与文档。

## Source Branch

`refactor/remove-transfer-driver`

## Source Commit

`f4a49c8`（基线 `main@85a443d`，生产代码 `59d5f7f`）

## Changed Files

- 迁移：`V38__remove_transfer_driver.sql` 增司机在途件转 `NETWORK` 保管（仅经 `transfer_item` 已发未收确认归属，`holder_kind=WORKER` 且 holder 为 `TRANSFER_DRIVER`，不误改普通配送员手持件）。
- 测试（11 改 + 1 新）：`TransferBatchHttpTests`、`TransferReceivingHttpTests`、`StationPickupClosureHttpTests`、`CourierLoadReturnHttpTests`、`CourierTripClosureHttpTests`、`CourierPickupHttpTests`、`ShowcaseAccessTests`、`IndustryAlignmentTests`、`PickupCodeTtlAndProofTests`、`CoreConcurrencyHttpTests`、`ParcelTraceHttpTests` 去司机两段式改单交接；新增 `V37ToV38UpgradeTests`。
- E2E：`web/tests/pickup-station.e2e.mjs` 重写为单交接（操作员实发、站长批签、操作员一次收回，无 confirmationId/司机携带）。
- 文档：删 `docs/specs/transfer-driver/`；同步 `MODULES`/`ARCHITECTURE`（新增 ADR-050、现行决策与引言取代说明）/`DATABASE`（V38 列与外键）/`ENGINEERING`（端点与岗位）/`PROJECT`/`ROADMAP` 及 `specs/README`、`identity`、`courier`、`station`、`pickup-station`、`fulfillment/0001–0003`；`node scripts/sync-doc-toc.mjs` 已同步并 `--check` 通过。
- 合理保留：`station-query-seed.sql` worker 306 `TRANSFER_DRIVER` 为 `StationSchedulingTests` wrong-role 负例夹具，V38 保留 legacy 枚举，删除会破坏排班边界测试。

## Tests

- Java 定向（真实 MySQL/Testcontainers，`-Dspring.test.context.cache.maxSize=1`）：上述 12 个测试类。
- 前端：`node --test tests/*.test.*`、`npm run build`（vue-tsc + vite）。
- 文档：`node scripts/sync-doc-toc.mjs --check`。
- `git diff --check`。

## Test Results

- `V37ToV38UpgradeTests` 2/2（V37 升级 + 空库直达两路径，司机在途件转 NETWORK、普通手持件不变、授权/异常去司机、列与外键删除、账号停用档案保留、交接/派费保全）。
- `TransferBatchHttpTests`、`TransferReceivingHttpTests`、`StationPickupClosureHttpTests` 全过。
- `CourierLoadReturnHttpTests`、`CourierTripClosureHttpTests`（16/16）单独跑全过。
- `CourierPickupHttpTests`、`ShowcaseAccessTests`、`IndustryAlignmentTests`、`PickupCodeTtlAndProofTests`、`CoreConcurrencyHttpTests`、`ParcelTraceHttpTests` 在 66 测试批次中全过（0 断言失败）。
- 前端 82/82 + 构建绿；doc TOC `--check` 通过；`git diff --check` 通过。
- 说明：本机内存紧张（NTFS 内核泄漏 + 高提交），多类同 JVM 跑时出现位置不固定的 `HttpTimeout`（10s 请求超时）偶发；隔离单跑均 BUILD SUCCESS，确认为环境偶发非代码缺陷。全量 `mvnw verify` 由协调者合入后在干净环境跑（CI Backend job）。

## Unverified Items

- `pickup-station.e2e.mjs` 已按单交接重写，但未在本机重新实跑（需隔离四服务 live 栈 + Playwright + 独立 MySQL）；契约由同名 Java HTTP 测试覆盖，真实浏览器复跑随协调者全量验收。
- 全量 `mvnw verify`、Compose Smoke、独立审查、PR/CI/合入归档待协调者。

## Blockers

无。
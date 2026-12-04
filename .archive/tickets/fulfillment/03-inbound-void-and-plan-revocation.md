# 03 入站实收作废与直派计划撤销收口

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `merged`（PR #25 · Merge Commit `89cd06125d87c2d244d8a12ee610974dc167fc72`）

**前置依赖 / Worktree** `#01` 已合入 `main`，`#02` 已集成至 `codex/stage4-integration`。从集成分支创建独立工作树 `codex/fulfillment-0003-03`，沿用已有作废字段。若确需新增迁移，从 `V22` 起排号。

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`、`docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md`、`docs/specs/planning/0002-release-home-pickup-authorizations.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、核心接口 L39–L77、异常与日志 L131–L169）
- **数据库 / 架构**：`docs/DATABASE.md`（`inbound_receipt`/`sort_credit` L134–L137、`delivery_plan`/`parcel_authorization` L146–L151）、`tickets/STATE.md`（L16、L27）
- **现状代码**：`fulfillment/InboundReceipts.java`、`fulfillment/SortCredits.java`、`fulfillment/InboundController.java`、`planning/DraftReleases.java`、`planning/DraftPlanController.java`

## 业务结果

1. **入站实收作废**：实现 `POST /api/v1/staff/inbound-receipts/{receiptId}/voids`，仅本网点调度可提交，带作废原因、`expectedVersion` 与 `Idempotency-Key`。在短事务内核对当前有效实收和包裹版本，且包裹尚未发生实物交接、无现行领件或分拨授权，才更新 `inbound_receipt.void_event_id` 与 `voided_at`。有对应有效计件时同步写入 `sort_credit.void_event_id` 扣回该笔计件，保留原实收和作废事件，以既有生成列 `active_parcel_id` 释放有效实收的唯一约束。作废后同一运单可再次确认实收。
2. **直派计划撤销**：实现 `POST /api/v1/staff/delivery-plans/{planId}/revocations`（本网点调度鉴权，校验 `expectedVersion` 与 `Idempotency-Key`）；短事务按锁序锁定 `operation_receipt → delivery_plan → parcel (升序) → parcel_authorization`，仅当本批关联包裹均未被扫码领走（无现行出站占用）时整批撤销现行 `parcel_authorization` 并将计划状态置为已撤销、保留审计流水；若任一包裹已领走或版本过期，整批返回 `409` 冲突并保持原状态不变。

## 验收场景

- [x] 入站错录作废：操作员将 `0018` 手工误录成同一网点尚未实收的 `0019`，误录已形成有效实收并计件。本网点调度作废后，原批次有效实收和原操作员有效计件各减一，保留原实收和作废人、时间、原因。真实 `0019` 到站后可新建一笔有效实收。
- [x] 入站作废权限与状态：本网点操作员和外网点调度提交作废均按现有权限契约拒绝。当前有效实收已有实物交接、仍有现行领件或分拨授权，或版本已过期时返回 `409`，实收和计件保持原值。
- [x] 直派计划撤销：未领件时整批撤销使配送员候领列表清空、再次扫码领件失败；任一包裹已领走时撤销整批 `409` 回滚；并发“撤销 vs 配送员领件”在 Testcontainers MySQL 8.4 下双先序结果严格一致。
- [x] 两入口均支持 `Idempotency-Key` 超时重放，同键不同内容返回 `409 IDEMPOTENCY_KEY_REUSED`。
- [x] 原计件员工可在本人计件明细查看作废运单和原因。其他员工不可查，同运单重收后的新有效计件和旧作废明细可同时查到。

## 接口契约

- 作废前可从 `GET /api/v1/staff/inbound-receipts/{receiptId}` 获取当前 `parcelVersion`。写入提交字符串 `expectedVersion` 和 1–256 字符的 `reason`，成功返回 `200` 及 `receiptId`、`parcelId`、`parcelVersion`、`voidEventId`、`reason`、`voidedAt`。
- 撤销提交字符串 `expectedVersion`，成功返回 `200` 及 `planId`、`planVersion`、`status`、`revokedCount`、`revokedAt`。撤销范围为计划历次发布关联的包裹，只有归属该计划的现行直派授权会被撤销。撤销后当前计划进入 `REVOKED`，重新安排通过新计划发布，授权版本保持递增。
- 两个写入都要求 `Idempotency-Key`。本单位非调度角色返回 `403`，外单位目标与不存在目标返回 `404`。冲突保留原状态，业务时间返回北京时间。

## 验收记录

- **Source Branch / Source Commit**：`codex/fulfillment-0003-03` / `33089a46bdc454f38f862a36a6397bef9212a8da`，基线 `5472cb3d96863a4afdd47249f3e66b64ede50c3d`。
- **Changed Files**：`InboundReceiptVoids`、`InboundReceipts`、`InboundController`、`ParcelStateMachine` 实现入站作废、重收和版本读取；`PlanRevocations`、`DraftPlanController`、`DraftPlanStore`、`DraftReleases`、`HomePickupAuthorizations` 实现及串行化计划撤销和重新发布；`TransferBatches` 支持已撤销件重新分拨；`RecipientParcels` 排除已作废实收。改动的测试见下方命令。
- **Tests / Test Results**（在 `delivery/`，Java 21，Testcontainers MySQL 8.4.13）：
  - `./mvnw.cmd -o '-Dtest=InboundReceiptTests,InboundBatchTests,ParcelStateMachineTests,CourierPickupHttpTests,CourierLoadReturnHttpTests,DraftPlanHttpTests,DraftAdjustmentHttpTests,TransferBatchHttpTests,TransferReceivingHttpTests,RecipientAuthTests' package`，退出码 `0`，91 项通过，生成 Spring Boot JAR。日志 `target/stage4-03-package.log`，结束时间 2026-12-04 22:02:02 +08:00。
  - 发布授权行锁移至实收、片区和约定共享锁之前后，补跑 `./mvnw.cmd -o '-Dtest=DraftPlanHttpTests,CourierPickupHttpTests,CourierLoadReturnHttpTests' package`，退出码 `0`，42 项通过并重新打包。日志 `target/stage4-03-lock-order.log`，结束时间 2026-12-04 22:03:21 +08:00。
  - 竞争测试在 MySQL 中锁住授权行，确认优先请求已持有包裹锁，再等待另一条 HTTP 请求排队。撤销先行时两件均失效；扫码先行时保留一件 `ACTIVE` 与一件 `USED`，计划状态保留。
- **开发者自检**：对照票内四类验收核对 HTTP 响应、落库和回滚。核对操作回执先于写锁、计划锁先于包裹锁、逐件按包裹 ID 升序加锁。确认代码提交覆盖 16 个后端源码和测试文件，`git diff --cached --check` 通过。
- **Unverified Items / Blockers**：批次全量 `verify`、浏览器接真实服务和实体扫码枪验收待做。幂等测试覆盖提交后同键再次请求及异参冲突，两个新入口的实际网络超时注入待验证。无当前阻塞。
- **Integration Branch / Integration Commit**：`codex/stage4-integration` / `3560c9c50460d3bf02062d6a091b14703c589c55`。
- **Integration Tests**：集成后的 `delivery/`、`web/` 与复审提交 `a54ebd8` 的差异检查通过，复用原票后端定向和前端构建证据。`node scripts/sync-doc-toc.mjs --check` 和 `git diff --check` 均通过。
- **PR**：[PR #25](https://github.com/kris-builder/delivery-dispatch/pull/25)，[后端全量 `verify` 和前端 CI 均通过](https://github.com/kris-builder/delivery-dispatch/actions/runs/47352640397)。

## Review 发现

- **审查者与基线**：T3 `gpt-6.2-sol` (`low`)，审查 `5472cb3..d77e434`，结论 `CHANGES_REQUESTED`（1 项 P2）。复用开发定向证据，`git diff --check` 通过。
- **有效发现**（P2，复审关闭） | `delivery/src/main/java/org/example/delivery/fulfillment/SortCredits.java:34` | [入站 Spec](../../../docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md#测试决定)要求扣回后明细可查原因。原查询过滤掉作废计件，原计件员工只能看到有效分拣数减少。沿用本人计件明细入口和现有页面，在会话授权范围内让原计件员工可查作废的运单及原因，保留有效计件统计和既有有效明细口径。补定向 HTTP 验证覆盖原计件人可查和同网点另一员工不可查，核对页面展示。仅修这一发现，不改作废及计划撤销事务。
- **返修 Source Branch / Source Commit**：`codex/fulfillment-0003-03-fix` / `d42ce54fc6e2fdaff34e218ddb04f5b626429cd7`，基线 `77306a0`。
- **返修 Changed Files**：`SortCredits.java` 在既有本人计件查询中增加 `voidedItems`，按原计件日和会话所属网点、员工查回关联作废事件的运单、原因和时间。`SortCreditsPanel.vue` 增加可展开的作废计件明细。`InboundReceiptTests.java` 验证原计件员工可见，同网点另一员工即使提交原员工 `employeeId` 也查不到，并验证再次实收后新有效计件与原作废明细并存。
- **返修 Tests / Test Results**：
  - 在 `delivery/` 以 Java 21 运行 `./mvnw.cmd -o '-Dtest=InboundReceiptTests#dispatcherVoidsMistakenReceiptAndOperatorCanReceiveTheRealParcel' test`。原实现退出码 `1`，作废明细预期 1 条、实际 0 条。日志 `delivery/target/stage4-03-credit-red.log`。
  - 在 `delivery/` 运行 `./mvnw.cmd -o '-Dtest=InboundReceiptTests,InboundBatchTests' package`，退出码 `0`。Testcontainers MySQL 8.4.13 上 26 项通过，生成 Spring Boot JAR。日志 `delivery/target/stage4-03-credit-package.log`，结束时间 2026-12-04 22:11:35 +08:00。
  - 在 `web/` 运行 `node --test tests/courierWorkbench.test.mjs tests/planningDraftPage.test.mjs tests/stationTime.test.ts tests/workbenchEntries.test.mjs` 和 `npm.cmd run build`，退出码均为 `0`，24 项通过，前端类型检查和生产构建通过。日志 `delivery/target/stage4-03-credit-web.log`。
  - 在 `web/` 运行 `node ../delivery/target/stage4-03-credit-page.mjs`，退出码 `0`。Playwright 用合成 API 响应加载真实前端产物，验证有效计件为 0 时仍可展开作废明细，保留前导零、显示原因和北京时间，刷新后同一运单的新有效计件和原作废记录分别可见。日志 `delivery/target/stage4-03-credit-page.log`。
- **返修开发者自检**：核对差异及暂存范围，`git diff --cached --check` 通过。查询仍按原计件日筛选，有效明细及统计沿用原过滤条件，作废原因来自同一实收的审计事件。
- **返修 Unverified Items / Blockers**：无返修阻塞。页面使用合成 API 响应，HTTP 权限与落库由真实 MySQL 定向测试覆盖。批次全量验证及实体扫码枪验收仍待进行。
- **复审结论**：原独立审查者复核 `77306a0..a54ebd8`，判定 `PASS WITH MERGE CHECKLIST`，关闭原 P2。`git diff --check` 通过，未重跑 Maven 或 Testcontainers。协调者已同步工程规范中的两个写入契约和本人计件查询契约。

## 交接摘要 (UTF-8)

- **目标与基线**：以 `5472cb3` 上已集成的 V21 为基线，复用有效实收生成列、计件作废字段、授权表和事件表。
- **本轮约束**：作废在站实收时保留原事件，包裹退回应到态；即使已领件后来实物回库，原入站实收仍因已有交接而不能作废。计划撤销和领件依赖相同包裹行锁；现行出站占用已结束且回库后恢复授权的包裹可随计划撤销。
- **下一步**：与 `#02` 同批合入，从更新后的 `main` 接续 `#04`，随后统一进行 Stage 4 收官验收。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无。作废原因及事件与原记录关联，作废实收在收件人公开查件中隐藏，重收显示新实收。
- **已晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：`ENGINEERING.md` 已记录作废、撤销及本人计件查询契约；`tickets/STATE.md` 已记录本票集成状态。

# 04 收货偏好硬约束与离线/批量扫码幂等同步

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `merged`（PR #26 · Merge Commit `9f7339b6c2907ebd33d98ab34ec295ddf2800dc2`）

**前置依赖 / Worktree** Stage 4 `#02`、`#03` 合入后，从更新的 `main` 创建独立工作树 `codex/fulfillment-0003-04`。基线为 V21，新增 Flyway 迁移从 V22 起排号。

## 必读范围（精准指针）

- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、异常与日志 L131–L169）
- **数据库 / 全局约束**：`tickets/STATE.md`（锁序与幂等约束 L16–L18）
- **前端对接参考**：本票「业务结果」与已合入主干的 `web/src/RecipientPage.vue`、`web/src/OfflineSyncPanel.vue`、`web/src/BatchOpsPanel.vue`。
- **现状代码**：`tracking/`（收件人逐票鉴权）、`fulfillment/DeliveryAgreements.java`、`fulfillment/InboundReceipts.java`、`fulfillment/CourierDelivery.java`

## 业务结果

1. **收货偏好下发与分拣硬约束（对应 2.7）**：
   - 新增/复用收件人偏好更新入口 `PUT /api/v1/recipient/preferences`（复用收件人会话与逐票归属防枚举 `404` 校验，持久化「必须上门 / 可投驿站或柜」约束，写入新版本 `delivery_agreement` 或偏好字段）。
   - 分拣扫码与驿站分拨发布读取该偏好硬约束：若运单约束为「必须上门」，扫码试图分入驿站格口或纳入驿站分拨时，服务端拦截并返回 `409 PREFERENCE_HOME_ONLY`。
2. **离线扫码队列批量同步与批量签收/问题件（对应 2.1 + 2.2）**：
   - 新增 `POST /api/v1/staff/scan-events/batch-sync`（`events: [{ clientEventId, waybillNo, action, occurredAt, payload }]`），通过 `scan_outbox` / `operation_receipt` 逐条幂等，单条业务冲突返回 `{ accepted, rejected: [{ clientEventId, code, message }] }` 不阻断其余合法条目。
   - 新增 `POST /api/v1/staff/delivery-signoffs/batch` 与 `POST /api/v1/staff/delivery-failures/batch`，按 `parcel_id` 升序加锁与逐票 `clientEventId` 幂等，通过 `ParcelStateMachine` 校验并返回 `{ succeeded, failed }` 明细。

## 验收场景

- [x] 收件人设定「必须上门」后，分拣/分拨到驿站返回 `409 PREFERENCE_HOME_ONLY`，改回允许驿站后正常放行；越权修改他人运单偏好返回同构 `404`。
- [x] 离线批量同步提交 5 条扫码（含 1 条重复 `clientEventId`、1 条非法状态），合法条目按序落库，重复条目幂等不重记，非法条目进入 `rejected` 明细。
- [x] 批量签收 10 件（含 1 件状态冲突）返回 9 成功 1 失败，并发重复提交不重复签收。

## 验收记录

- **Source Branch / Source Commit**：`codex/fulfillment-0003-04` / `88be751d0ec9ae746b6cad01ec0aa5dacfc49914`，实际基线 `b26c1e4`（V21）。
- **Changed Files**：V22 迁移、`RecipientParcels` 与收件人控制器、`TransferBatches`、`CourierBatchScans` 及其控制器、原领件和投递写入口、幂等回执、Vue 收件人详情 / 离线扫码 / 批量作业及相应测试。逐文件范围见 `git show --stat 88be751`。
- **Tests / Test Results**（北京时间 2026-12-05，合成数据，隔离库）：
  - 最终后端复跑 `mvnw.cmd -B -Dtest=RecipientAuthTests,RecipientMigrationTests,TransferBatchHttpTests,CourierTripClosureHttpTests,ParcelStateMachineTests -Dsurefire.exitTimeout=30 test`，27 项通过，退出码 0。覆盖 V22 空库和既有履约数据升级、5 条离线记录的队列顺序 / 重复 / 状态冲突、10 件正反序并发重放各返回 9 成功 1 失败、问题件回执幂等及数据库故障后原 ID 重试。日志 `%TEMP%/s4-04-mysql-verified.log`。
  - 后端第一轮定向 HTTP + MySQL 8.4.13 共 5 项通过，退出码 0。扩大回归时，共用账号查件夹具被两个测试各插入一次，出现运单唯一键冲突。已让偏好授权断言复用查件测试的同一份夹具。
  - `mvnw.cmd -B -DskipTests package` 退出码 0。日志 `%TEMP%/s4-04-package.log`。
  - `node --test tests/batchScanApi.test.ts tests/courierWorkbench.test.mjs tests/workbenchEntries.test.mjs` 20 项通过，`npm run build`（含 `vue-tsc`）通过，均退出码 0。日志 `%TEMP%/s4-04-web-tests.log`、`%TEMP%/s4-04-web-build.log`。
  - 真实浏览器冒烟 1 轮通过，退出码 0。Playwright + Edge，Vite `5549`、Java `8849`、独立 MySQL `33429`。收件人保存必须上门，分拨候选扫码与已选件发布均返回 `409 PREFERENCE_HOME_ONLY`，改回允许后扫码和发布通过。断网入队后恢复网络自动回传，随后完成批量签收、批量问题件，核对三个包裹状态、分拨批次数及离线时间回执。日志及本地复现夹具与脚本在 `%TEMP%/s4-04-smoke/`。T3 浏览器仍在下载，使用仓库已有 Playwright 运行。
- **开发自检**：核对角色、CSRF、运单精确匹配、越权和不存在同构 404、重放归属、旧接口回执、逐票事务边界及 Flyway 默认值。检查暂存差异与范围，根工作树保留原有 `docs/ORCHESTRATION.md` 改动。
- **Unverified Items / Blockers**：合入后的 Stage 4 全量 `verify` 与真实扫码枪验收待做。开发阻塞无。

## Review 发现

- **审查与基线**：#04 独立审查，`c22834f4412ad1cef4df02b9499e7907e0475fe4`。
- **有效发现**：P2 · `web/src/OfflineSyncPanel.vue:29`。同一账号两个标签页各持有过期数组，扫入或收到回包时整数组覆盖本机存储，可能丢失未上传的扫码记录。
- **返修**：沿用账号作用域、原 `localStorage` 键及存储格式。入队、应用回包和清除已处理记录都在同账号 Web Lock 内重读最新数据再写回，其他标签页用 `storage` 事件刷新。同步请求在锁外等待，回包只更新此批提交且仍待同步的 ID。已拒绝条目保留原因，请求失败保留原 ID 重试。
- **定向回归**：北京时间 2026-12-05，`node web/tests/offlineQueue.e2e.mjs`（本地 Vite `5550`，Playwright + Edge，合成 API）。旧实现退出码 1，双页同时入队后持久化队列缺失 `000RIGHT`（`%TEMP%/s4-04-fix1-red.log`）。修复后退出码 0，验证已有待传记录、双页离线扫码并重新打开、500 后原 ID 重试、同步等待时另一页入队、回包忽略未提交 ID、异常明细和账号隔离（`%TEMP%/s4-04-fix1-green.log`）。
- **其他验证**：同上三组前端测试 20 项及 `npm run build` 均通过，退出码 0（`%TEMP%/s4-04-fix1-web-tests.log`、`%TEMP%/s4-04-fix1-build.log`）。复用前一轮 MySQL 27 项和真实服务浏览器冒烟。合并清单已补充 fulfillment/0003 Spec 和 ENGINEERING 公开接口，并通过 `node scripts/sync-doc-toc.mjs --check`。
- **复审结论**：PASS。原审查者定向复核返修提交，确认同账号双页持久化、回包期间新增扫码保留及账号隔离。核对 Edge 回归和接口文档，P2 已关闭。

## 交接摘要 (UTF-8)

- **目标与基线**：在不破坏既有 `api.ts` 旧契约和 `waybill_no` 精确匹配的前提下，落地合规硬约束与批量幂等接口；真实短信(2.3)/VRP导航(2.4)/水印POD(2.6) 不在本票范围内。
- **本轮约束**：严格按 `parcel_id` 升序锁定批量条目；`occurredAt` 与落库时间统一 `+08:00`。
- **接口**：偏好 PUT 接收 `{parcelId, homeOnly}`，查件详情回传 `homeOnly`。离线支持 `PICKUP`、`SIGNOFF`、`FAILURE`，`payload` 可带领件授权版本或问题件原因。在线两种批量入口接收 `{items: [{clientEventId, parcelId, reasonCode?}]}`，失败登记需要原因。每批 1–100 条。成功数组为去重后的 `clientEventId`，失败明细带原标识和错误。
- **提交语义**：离线按入队顺序执行，在线投递批量按数字 `parcel_id` 升序执行。每件独立使用 `READ_COMMITTED`，沿用原写入锁序与状态机。业务冲突只回滚当件并继续，数据库故障返回 500，已提交项可用原 ID 重放。客户端扫码时间按北京时间保存在回执，履约状态和审计事件继续使用服务端提交链路时间。
- **下一步**：集成及 PR 通过后，随 Stage 4 收官执行 1 次主线全量 `verify` 与自动复盘。

## 偏差登记与知识晋升（Deviations & Promotion）

- **实现决定**：驿站分拣使用现有带目标驿站的候选扫码入口。偏好存于 `parcel.preference_home_only`，作为新扫码与发布的准入约束。已提交的约定、授权与保管事实沿用原有履约流程。
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无

## 收官验收与流程复盘

- PR #26 前后端 CI 通过。合入后主干后端全量 verify 通过（2m58s），前端测试与构建通过（24s）。[主干 CI](https://github.com/kris-builder/delivery-dispatch/actions/runs/47529008615)
- #04 共 2 个 T3 对话、4 轮执行。开发首轮约 13 分钟，返修约 5 分钟，首次审查约 80 秒，定向复核约 23 秒。有效发现 1 项 P2，无重复发现，短时轮询 0 次。时长按外层工具观察，内部步骤耗时和 token 不可观测。
- #25 单独推送归档额外触发了全量 CI。#26 本地立即归档，随 Stage 5 首批 PR 同步文档，复用合入触发的主干 CI。P2 仅补双标签页定向回归。
- 现场扫码枪、真实承运商签名与网络超时注入尚未验证。

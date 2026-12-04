# 04 收货偏好硬约束与离线/批量扫码幂等同步

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `ready-for-agent`

**前置依赖 / Worktree** 从已集成 Stage 4 `#02`、`#03` 的 `codex/stage4-integration` 创建独立工作树 `codex/fulfillment-0003-04`。当前基线为 V21，新增 Flyway 迁移从 V22 起排号。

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

- [ ] 收件人设定「必须上门」后，分拣/分拨到驿站返回 `409 PREFERENCE_HOME_ONLY`，改回允许驿站后正常放行；越权修改他人运单偏好返回同构 `404`。
- [ ] 离线批量同步提交 5 条扫码（含 1 条重复 `clientEventId`、1 条非法状态），合法条目按序落库，重复条目幂等不重记，非法条目进入 `rejected` 明细。
- [ ] 批量签收 10 件（含 1 件状态冲突）返回 9 成功 1 失败，并发重复提交不重复签收。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：在不破坏既有 `api.ts` 旧契约和 `waybill_no` 精确匹配的前提下，落地合规硬约束与批量幂等接口；真实短信(2.3)/VRP导航(2.4)/水印POD(2.6) 不在本票范围内。
- **本轮约束**：严格按 `parcel_id` 升序锁定批量条目；`occurredAt` 与落库时间统一 `+08:00`。
- **下一步**：用真实接口接通主干的偏好、离线扫码和批量作业面板，随 Stage 4 收官执行 1 次主线全量 `verify` 与自动复盘。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待开发结束后按实际核填）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无（待开发结束后按实际核填）

# 03 入站实收作废与直派计划撤销收口

**所属 Spec** `fulfillment/0003`（链接：`../../../docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`）

**状态** `blocked`

**前置依赖 / Worktree** 依赖 `fulfillment/0003#01` 合入 `main`；若与 `02` 并行且不新增迁移可同批基于 `01` 后主干开工作树 `codex/fulfillment-0003-03`（若需迁移须串行排版本号）

## 必读范围（精准指针）

- **Spec**：`docs/specs/fulfillment/0003-fsm-brand-adapter-and-intercept-webhook.md`、`docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md`、`docs/specs/planning/0002-release-home-pickup-authorizations.md`
- **工程规范**：`docs/ENGINEERING.md`（通用契约 L18–L32、核心接口 L39–L77、异常与日志 L131–L169）
- **数据库 / 架构**：`docs/DATABASE.md`（`inbound_receipt`/`sort_credit` L134–L137、`delivery_plan`/`parcel_authorization` L146–L151）、`tickets/STATE.md`（L16、L27）
- **现状代码**：`fulfillment/InboundReceipts.java`、`fulfillment/SortCredits.java`、`fulfillment/InboundController.java`、`planning/DraftReleases.java`、`planning/DraftPlanController.java`

## 业务结果

1. **入站实收作废**：实现 `POST /api/v1/staff/inbound-receipts/{receiptId}/voids`（本网点操作员/调度鉴权，带 `Idempotency-Key` 写入 `operation_receipt`）；在短事务内校验包裹仍处于刚入站未出库/未进入生效授权或未领出状态，更新 `inbound_receipt.void_event_id` 与 `voided_at`（借助既有生成列 `active_parcel_id` 释放重复约束槽位），同步写入 `sort_credit.void_event_id` 扣回该笔分拣计件，并保留原实收与作废事件。作废后同一运单可再次正确入站实收。
2. **直派计划撤销**：实现 `POST /api/v1/staff/delivery-plans/{planId}/revocations`（本网点调度鉴权，校验 `expectedVersion` 与 `Idempotency-Key`）；短事务按锁序锁定 `operation_receipt → delivery_plan → parcel (升序) → parcel_authorization`，仅当本批关联包裹均未被扫码领走（无现行出站占用）时整批撤销现行 `parcel_authorization` 并将计划状态置为已撤销、保留审计流水；若任一包裹已领走或版本过期，整批返回 `409` 冲突并保持原状态不变。

## 验收场景

- [ ] 入站错录作废：作废后原实收与作废事件双留痕、`sort_credit` 净计件扣减为 0、同运单可重新入站；外网点员工或已领出包裹作废均被拒绝（`403`/`409`）。
- [ ] 直派计划撤销：未领件时整批撤销使配送员候领列表清空、再次扫码领件失败；任一包裹已领走时撤销整批 `409` 回滚；并发“撤销 vs 配送员领件”在 Testcontainers MySQL 8.4 下双先序结果严格一致。
- [ ] 两入口均支持 `Idempotency-Key` 超时重放，同键不同内容返回 `409 IDEMPOTENCY_KEY_REUSED`。

## 验收记录

- **Source Branch / Source Commit**：
- **Changed Files**：
- **Tests / Test Results**：
- **Unverified Items / Blockers**：入站实收作废的岗位授权需要确认。本票列出本网点操作员和调度，而 [入站 Spec](../../../docs/specs/fulfillment/0001-inbound-scan-and-area-matching.md#实现决定) 和 [模块业务流](../../../docs/MODULES.md) 均由网点调度作废。协调者建议沿用现有调度边界。若业务确认操作员也可执行，先在权威契约记录授权变更，再派发本票。

## Review 发现

- **审查者与基线**：
- **有效发现**（严重度 | `file:line` | 依据与修复要求）：
- **复审结论**：

## 交接摘要 (UTF-8)

- **目标与基线**：补齐 `STATE.md` 长期登记的两处收口待办，并全面走通 `ParcelStateMachine` 校验。
- **本轮约束**：严格沿用全局加锁序（`delivery_plan` 必须在 `parcel` 之前锁定，`parcel` 升序锁定）；外网点调度/操作员越权或配送员越权调用全部拒绝。
- **下一步**：完成后与 `01`、`02` 汇总进入 Stage 4 批次验收，随后启动 Stage 5（Redis 治理）。

## 偏差登记与知识晋升（Deviations & Promotion）

- **偏离原 Spec 的改动**：无（待开发结束后按实际核填）
- **需晋升至 `tickets/STATE.md` 或 `docs/` 的长期规则**：无（待开发结束后按实际核填）
